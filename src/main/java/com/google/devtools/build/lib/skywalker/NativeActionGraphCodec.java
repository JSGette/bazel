// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.LabelSyntaxException;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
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
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Canonical configured-action identities plus a delegate's ordinary native graph records. Native
 * options are encoded in full, never reconstructed from a process-local checksum cache. Unsupported
 * owner families and option representations fail explicitly; action values use the external bridge.
 */
public final class NativeActionGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x5357414b;
  private final DiskBackedProcessableGraph.Codec ordinary;
  private final ObjectCodecs optionsCodec;
  private final int maximumBytes;
  private final String formatId;

  public NativeActionGraphCodec(
      DiskBackedProcessableGraph.Codec ordinary, FileSystem fileSystem, int maximumBytes) {
    this.ordinary = java.util.Objects.requireNonNull(ordinary);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Native action key ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
    var registry =
        AutoRegistry.get()
            .getBuilder()
            .addReferenceConstant(fileSystem)
            .computeChecksum(true)
            .build();
    optionsCodec =
        new ObjectCodecs(
            registry,
            ImmutableClassToInstanceMap.builder()
                .put(FileSystem.class, fileSystem)
                .put(RootCodecDependencies.class, new RootCodecDependencies())
                .build());
    formatId =
        "native-configured-action-keys-v1:"
            + HexFormat.of().formatHex(registry.getChecksum())
            + ":"
            + ordinary.formatId();
  }

  @Override
  public String formatId() {
    return formatId;
  }

  @Override
  public byte[] encodeKey(SkyKey key, int limit) throws IOException {
    var buffer = new BoundedOutput(Math.min(limit, maximumBytes));
    var out = new DataOutputStream(buffer);
    out.writeInt(MAGIC);
    if (!(key instanceof ActionLookupData action)) {
      out.writeByte(0);
      byte[] encoded = ordinary.encodeKey(key, Math.min(limit, maximumBytes) - 9);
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
    writeText(out, target.getLabel().getCanonicalForm());
    out.writeBoolean(target.getExecutionPlatformLabel() != null);
    if (target.getExecutionPlatformLabel() != null) {
      writeText(out, target.getExecutionPlatformLabel().getCanonicalForm());
    }
    out.writeBoolean(target.shouldApplyRuleTransition());
    out.writeBoolean(target.getConfigurationKey() != null);
    if (target.getConfigurationKey() != null) {
      BuildOptions options = target.getConfigurationKey().getOptions();
      // Avoid BuildOptions.Codec, which writes only a checksum and requires a live options map.
      try {
        optionsCodec.serializeMemoizedToStream(
            ImmutableList.of(options.getNativeOptions().asList(), options.getStarlarkOptions()),
            buffer,
            4096);
      } catch (SerializationException | RuntimeException e) {
        throw new IOException("Unsupported native action configuration", e);
      }
    }
    return buffer.finish();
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
      var target = ConfiguredTargetKey.builder().setLabel(readLabel(in));
      if (readBoolean(in)) {
        target.setExecutionPlatformLabel(readLabel(in));
      }
      target.setShouldApplyRuleTransition(readBoolean(in));
      if (readBoolean(in)) {
        try {
          Object decoded = optionsCodec.deserializeMemoized(in.readAllBytes());
          if (!(decoded instanceof List<?> parts)
              || parts.size() != 2
              || !(parts.get(0) instanceof List<?> fragments)
              || !(parts.get(1) instanceof Map<?, ?> starlark)) {
            throw new IOException("Invalid native action configuration record");
          }
          BuildOptions.Builder builder = BuildOptions.builder();
          for (Object fragment : fragments) {
            if (!(fragment instanceof FragmentOptions nativeOptions)) {
              throw new IOException("Invalid native option fragment");
            }
            builder.addFragmentOptions(nativeOptions);
          }
          for (var entry : starlark.entrySet()) {
            if (!(entry.getKey() instanceof Label label)) {
              throw new IOException("Invalid native Starlark option label");
            }
            builder.addStarlarkOption(label, entry.getValue());
          }
          target.setConfigurationKey(BuildConfigurationKey.create(builder.build()));
        } catch (SerializationException | RuntimeException e) {
          throw new IOException("Could not reconstruct native action configuration", e);
        }
      }
      var owner = target.build();
      result =
          shareable
              ? ActionLookupData.create(owner, index)
              : ActionLookupData.createUnshareable(owner, index);
    } else {
      throw new IOException("Unknown native action key tag");
    }
    if (in.available() != 0 || !Arrays.equals(bytes, encodeKey(result, bytes.length))) {
      throw new IOException("Noncanonical native action graph key");
    }
    return result;
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    int value = in.readUnsignedByte();
    if (value > 1) {
      throw new IOException("Invalid native action boolean");
    }
    return value != 0;
  }

  private static void writeText(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static Label readLabel(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available()) {
      throw new IOException("Invalid native action label length");
    }
    try {
      String text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(in.readNBytes(length)))
              .toString();
      Label label = Label.parseCanonical(text);
      if (!label.getCanonicalForm().equals(text)) {
        throw new IOException("Noncanonical native action label");
      }
      return label;
    } catch (LabelSyntaxException e) {
      throw new IOException("Invalid native action label", e);
    }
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
