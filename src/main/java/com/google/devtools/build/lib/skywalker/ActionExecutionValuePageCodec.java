// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.ArchivedTreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.ArtifactSerializationContext;
import com.google.devtools.build.lib.actions.Artifact.ConstantMetadataArtifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.UnresolvedSymlinkArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.BuildOptions.OptionsChecksumCache;
import com.google.devtools.build.lib.pkgcache.PackagePathCodecDependencies;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.skyframe.TreeArtifactValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import javax.annotation.Nullable;

/**
 * Command-local native payload codec; it deliberately has no analysis or live-value dependencies.
 */
final class ActionExecutionValuePageCodec {
  // Native BuildOptions equality is its checksum. Key binding needs that identity, not a primed
  // process-local options map. This dependency cannot be used to reconstruct graph keys.
  private static final OptionsChecksumCache ENCODE_ONLY_OPTIONS =
      new OptionsChecksumCache() {
        @Override
        public BuildOptions getOptions(String checksum) {
          throw new IllegalStateException("Action key bindings cannot reconstruct build options");
        }

        @Override
        public boolean prime(BuildOptions options) {
          return true;
        }
      };
  private static final Class<?> REGULAR_METADATA_CLASS =
      FileArtifactValue.createForNormalFile(new byte[0], null, 0).getClass();
  private static final Class<?> RESOLVED_METADATA_CLASS =
      FileArtifactValue.createFromExistingWithResolvedPath(
              FileArtifactValue.createForNormalFile(new byte[0], null, 0),
              PathFragment.create("/skywalker-metadata-class"))
          .getClass();
  private static final String UNRESOLVED_METADATA_CLASS_NAME =
      FileArtifactValue.class.getName() + "$UnresolvedSymlinkArtifactValue";
  private static final int MAX_UNRESOLVED_TARGET_CHARS = 4096;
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
        "action-execution-local-files-trees-v4:" + HexFormat.of().formatHex(registry.getChecksum());
  }

  String identity() {
    return identity;
  }

  /** The payload omits this key, so a graph descriptor must bind its exact native encoding. */
  byte[] encodeKey(ActionLookupData key, int maximumBytes) throws IOException {
    var output = new LimitedOutput(maximumBytes);
    try {
      var header = new DataOutputStream(output);
      header.writeUTF("SkyWalkerNativeActionKeyV1");
      header.writeInt(key.getActionIndex());
      header.writeBoolean(key.valueIsShareable());
      codecs(key).serializeMemoizedToStream(key.getActionLookupKey(), output, 4096);
      return Arrays.copyOf(output.buffer, output.size);
    } catch (SerializationException | RuntimeException e) {
      throw new IOException("could not encode native action key", e);
    }
  }

  /** A reason, rather than an unsafe generic serialization fallback, for unsupported values. */
  @Nullable
  String unsupportedReason(ActionLookupData key, ActionExecutionValue value) {
    if (value.getRichArtifactData() != null || !value.getDiscoveredModules().isEmpty()) {
      return "rich data or discovered modules";
    }
    if (value.getAllFileValues().isEmpty() && value.getAllTreeArtifactValues().isEmpty()) {
      return "no ordinary outputs";
    }
    for (var entry : value.getAllFileValues().entrySet()) {
      Artifact artifact = entry.getKey();
      if (artifact.getClass() != DerivedArtifact.class
          && artifact.getClass() != ConstantMetadataArtifact.class
          && artifact.getClass() != UnresolvedSymlinkArtifact.class) {
        return "nonordinary derived artifact";
      }
      if (!((DerivedArtifact) artifact).getGeneratingActionKey().equals(key)) {
        return "output belongs to another action key";
      }
      if (artifact.getPath().getFileSystem() != fileSystem) {
        return "output belongs to another filesystem";
      }
      FileArtifactValue metadata = entry.getValue();
      if (artifact.getClass() == UnresolvedSymlinkArtifact.class) {
        if (!isNativeUnresolvedSymlinkMetadata(metadata)) {
          return "invalid unresolved symlink metadata";
        }
        continue;
      }
      if (metadata.getClass() != REGULAR_METADATA_CLASS
          && !isResolvedLocalRegularMetadata(metadata)) {
        return "nonlocal or nonregular output metadata";
      }
      if (metadata.getDigest() == null || metadata.getSize() < 0) {
        return "invalid regular output metadata";
      }
    }
    for (var entry : value.getAllTreeArtifactValues().entrySet()) {
      if (key.getActionLookupKey().functionName().equals(SkyFunctions.ACTION_TEMPLATE_EXPANSION)) {
        return "action-template tree outputs";
      }
      if (!(entry.getKey() instanceof TreeArtifact parent) || parent.isSubTreeArtifact()) {
        return "nonordinary or subtree output";
      }
      if (!parent.hasGeneratingActionKey() || !parent.getGeneratingActionKey().equals(key)) {
        return "tree output belongs to another action key";
      }
      if (parent.getPath().getFileSystem() != fileSystem) {
        return "tree output belongs to another filesystem";
      }
      TreeArtifactValue tree = entry.getValue();
      // The native generated deserialized subclass is package-private. Accept that exact class,
      // not arbitrary subclasses/markers with additional semantics the native codec cannot prove.
      if (tree.getClass() != TreeArtifactValue.class
          && !tree.getClass()
              .getName()
              .equals(TreeArtifactValue.class.getName() + "_AutoCodec$Deserialized")) {
        return "unknown or missing tree metadata";
      }
      if (tree.isEntirelyRemote() || tree.getResolvedPath().isPresent()) {
        return "remote or resolved-path tree metadata";
      }
      long childBytes = 0;
      for (var child : tree.getChildValues().entrySet()) {
        if (child.getKey().getParent() != parent
            || !child.getKey().isChildOfDeclaredDirectory()
            || !child.getKey().getGeneratingActionKey().equals(key)) {
          return "tree child parent or generating action mismatch";
        }
        if (!isLocalRegularMetadata(child.getValue())) {
          return "nonlocal or nonregular tree child metadata";
        }
        if (child.getValue().getSize() > Long.MAX_VALUE - childBytes) {
          return "invalid tree child byte total";
        }
        childBytes += child.getValue().getSize();
      }
      if (tree.getTotalChildBytes() != childBytes) {
        return "invalid tree child byte total";
      }
      if (tree.getArchivedRepresentation().isPresent()) {
        var archive = tree.getArchivedRepresentation().orElseThrow();
        if (archive.archivedTreeFileArtifact().getParent() != parent
            || !archive
                .archivedTreeFileArtifact()
                .equals(ArchivedTreeArtifact.createForTree(parent))) {
          return "nondefault or mismatched tree archive";
        }
        if (!isLocalRegularMetadata(archive.archivedFileValue())) {
          return "nonlocal or nonregular archive metadata";
        }
      }
    }
    return null;
  }

  private boolean isNativeUnresolvedSymlinkMetadata(FileArtifactValue metadata) {
    // The native class is private and final. Binary name plus its defining class loader uniquely
    // identifies that class without reflection over fields or a factory that would read a link.
    Class<?> type = metadata.getClass();
    if (type.getClassLoader() != FileArtifactValue.class.getClassLoader()
        || !type.getName().equals(UNRESOLVED_METADATA_CLASS_NAME)) {
      return false;
    }
    String target = metadata.getUnresolvedSymlinkTarget();
    if (target == null
        || target.length() > MAX_UNRESOLVED_TARGET_CHARS
        || metadata.getDigest() == null
        || metadata.getSize() != 0) {
      return false;
    }
    // Match the native constructor exactly. Native equals compares only digest, so checking the
    // text/digest relationship separately also rejects a malformed record with altered link text.
    byte[] expected =
        fileSystem
            .getDigestFunction()
            .getHashFunction()
            .hashString(target, StandardCharsets.ISO_8859_1)
            .asBytes();
    expected[0] ^= (byte) 0xff;
    return Arrays.equals(expected, metadata.getDigest());
  }

  private static boolean isLocalRegularMetadata(FileArtifactValue metadata) {
    return metadata.getClass() == REGULAR_METADATA_CLASS
        && metadata.getDigest() != null
        && metadata.getSize() >= 0;
  }

  private static boolean isResolvedLocalRegularMetadata(FileArtifactValue metadata) {
    if (metadata.getClass() != RESOLVED_METADATA_CLASS) {
      return false;
    }
    // The native wrapper's delegate is private and has no public accessor. Its other getters
    // delegate, so scalar checks alone cannot distinguish regular, remote, inline or custom data.
    // Compare with a native regular wrapper on the LEFT: ResolvedSymlinkArtifactValue.equals
    // calls that known delegate's equals, and the final RegularFileArtifactValue class first
    // checks the other delegate's exact type, then digest, contents proxy and size. Reversing
    // equality would allow an unknown delegate's equals implementation to claim compatibility.
    try {
      PathFragment resolved = metadata.getResolvedPath();
      byte[] digest = metadata.getDigest();
      long size = metadata.getSize();
      if (resolved == null || !resolved.isAbsolute() || digest == null || size < 0) {
        return false;
      }
      var regular =
          FileArtifactValue.createForNormalFile(digest, metadata.getContentsProxy(), size);
      return FileArtifactValue.createFromExistingWithResolvedPath(regular, resolved)
          .equals(metadata);
    } catch (RuntimeException unsupportedDelegate) {
      // Unknown delegates may reject even these scalar reads. They are outside this finite codec.
      return false;
    }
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
            .put(OptionsChecksumCache.class, ENCODE_ONLY_OPTIONS)
            .put(RootCodecDependencies.class, new RootCodecDependencies())
            // This pager is bound to one native runtime/filesystem. The native resolved-symlink
            // codec can preserve the exact absolute path using AbsoluteRoot, without a package
            // lookup, filesystem I/O, source-root assumptions or captured source artifacts.
            .put(
                PackagePathCodecDependencies.class,
                () -> ImmutableList.of(Root.absoluteRoot(fileSystem)))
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
