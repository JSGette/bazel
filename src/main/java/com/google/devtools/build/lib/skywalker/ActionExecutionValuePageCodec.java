// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.ArtifactSerializationContext;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import javax.annotation.Nullable;

/**
 * Command-local native payload codec; it deliberately has no analysis or live-value dependencies.
 */
final class ActionExecutionValuePageCodec {
  private static final Class<?> REGULAR_METADATA_CLASS =
      FileArtifactValue.createForNormalFile(new byte[0], null, 0).getClass();
  private final FileSystem fileSystem;
  private final ObjectCodecRegistry registry;
  private final String identity;

  ActionExecutionValuePageCodec(FileSystem fileSystem) {
    this.fileSystem = fileSystem;
    registry =
        AutoRegistry.get()
            .getBuilder()
            .addReferenceConstant(fileSystem)
            .computeChecksum(true)
            .build();
    identity =
        "action-execution-local-files-v1:" + HexFormat.of().formatHex(registry.getChecksum());
  }

  String identity() {
    return identity;
  }

  /** A reason, rather than an unsafe generic serialization fallback, for unsupported values. */
  @Nullable
  String unsupportedReason(ActionLookupData key, ActionExecutionValue value) {
    if (!value.getAllTreeArtifactValues().isEmpty()) {
      return "tree outputs";
    }
    if (value.getRichArtifactData() != null || !value.getDiscoveredModules().isEmpty()) {
      return "rich data or discovered modules";
    }
    if (value.getAllFileValues().isEmpty()) {
      return "no ordinary outputs";
    }
    for (var entry : value.getAllFileValues().entrySet()) {
      Artifact artifact = entry.getKey();
      if (artifact.getClass() != DerivedArtifact.class) {
        return "nonordinary derived artifact";
      }
      if (!((DerivedArtifact) artifact).getGeneratingActionKey().equals(key)) {
        return "output belongs to another action key";
      }
      if (artifact.getPath().getFileSystem() != fileSystem) {
        return "output belongs to another filesystem";
      }
      FileArtifactValue metadata = entry.getValue();
      if (metadata.getClass() != REGULAR_METADATA_CLASS) {
        return "nonlocal or nonregular output metadata";
      }
      if (metadata.getDigest() == null || metadata.getSize() < 0) {
        return "invalid regular output metadata";
      }
    }
    return null;
  }

  byte[] encode(ActionLookupData key, ActionExecutionValue value, int maximumBytes)
      throws IOException {
    String reason = unsupportedReason(key, value);
    if (reason != null) {
      throw new IOException("unsupported action payload: " + reason);
    }
    var output = new LimitedOutput(maximumBytes);
    try {
      codecs(key).serializeMemoizedToStream(value, output, 4096);
      return Arrays.copyOf(output.buffer, output.size);
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("could not encode native action payload", e);
    }
  }

  ActionExecutionValue decode(ActionLookupData key, byte[] payload) throws IOException {
    try {
      Object restored = codecs(key).deserializeMemoized(payload);
      if (!(restored instanceof ActionExecutionValue value)) {
        throw new IOException("action page contains another value type");
      }
      String reason = unsupportedReason(key, value);
      if (reason != null) {
        throw new IOException("decoded action page is unsupported: " + reason);
      }
      return value;
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("could not decode native action payload", e);
    }
  }

  private ObjectCodecs codecs(ActionLookupData key) {
    // Only the already-retained graph identity is supplied. In particular, no original Artifact,
    // ActionExecutionValue, Action, ArtifactFactory, PackageValue, or Skyframe lookup is captured.
    var artifactContext =
        new ArtifactSerializationContext() {
          @Override
          public SourceArtifact getSourceArtifact(
              PathFragment path, ArtifactRoot root, ArtifactOwner owner) {
            throw new IllegalStateException("source artifacts are not action page outputs");
          }

          @Override
          public boolean includeGeneratingActionKey(
              DerivedArtifact artifact, SerializationDependencyProvider context) {
            if (!artifact.getGeneratingActionKey().equals(key)) {
              throw new IllegalStateException("action page output owner mismatch");
            }
            return false;
          }

          @Override
          public ActionLookupData getOmittedGeneratingActionKey(
              SerializationDependencyProvider context) {
            return key;
          }
        };
    return new ObjectCodecs(
        registry,
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, fileSystem)
            .put(RootCodecDependencies.class, new RootCodecDependencies())
            .put(ArtifactSerializationContext.class, artifactContext)
            .build());
  }

  private static final class LimitedOutput extends OutputStream {
    private final byte[] buffer;
    private int size;

    private LimitedOutput(int maximumBytes) {
      buffer = new byte[maximumBytes];
    }

    @Override
    public void write(int value) throws IOException {
      requireCapacity(1);
      buffer[size++] = (byte) value;
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
      requireCapacity(length);
      System.arraycopy(bytes, offset, buffer, size, length);
      size += length;
    }

    private void requireCapacity(int length) throws IOException {
      if (length > buffer.length - size) {
        throw new IOException("native action payload exceeds configured page limit");
      }
    }
  }
}
