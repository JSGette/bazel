// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.skyframe.ArtifactFunction.MissingArtifactValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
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
import java.util.Arrays;
import java.util.Objects;

/**
 * Source artifact identities and immutable file observations for the experimental graph.
 *
 * <p>Source owners do not participate in key equality, but remain in the full key record for native
 * diagnostics. Only NULL_OWNER and configured-target owners are supported. The graph must use
 * {@link #encodeKeyIdentity} for lookup and preserve full records for node/edge reconstruction. No
 * owner or configuration lookup table is retained.
 *
 * <p>File observations preserve digest, size and immutable contents proxy without filesystem reads.
 * Directory observations preserve the native timestamp or digest, and missing sources retain their
 * complete diagnostic. Remote materialization state, exception/event wrappers and derived artifact
 * keys remain unsupported. Encoded ceilings do not measure decoded object allocation.
 */
public final class NativeArtifactGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53575332;
  private static final int KEY = 1;
  private static final int VALUE = 2;
  private static final Class<?> REGULAR_FILE_CLASS =
      FileArtifactValue.createForNormalFile(new byte[0], null, 0).getClass();
  private static final Class<?> DIRECTORY_MTIME_CLASS =
      FileArtifactValue.createForDirectoryWithMtime(0).getClass();
  private static final Class<?> DIRECTORY_HASH_CLASS =
      FileArtifactValue.createForDirectoryWithHash(new byte[0]).getClass();
  private final NativeActionGraphCodec ordinary;
  private final FileSystem fileSystem;
  private final int maximumBytes;

  public NativeArtifactGraphCodec(
      NativeActionGraphCodec ordinary, FileSystem fileSystem, int maximumBytes) {
    this.ordinary = Objects.requireNonNull(ordinary);
    this.fileSystem = Objects.requireNonNull(fileSystem);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Native artifact ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
  }

  @Override
  public String formatId() {
    return "native-source-artifacts-v2:" + ordinary.formatId();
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
    if (key instanceof SourceArtifact source) {
      out.writeByte(1);
      ArtifactOwner owner = source.getArtifactOwner();
      if (owner != ArtifactOwner.NULL_OWNER && !(owner instanceof ConfiguredTargetKey)) {
        throw new IOException(
            "Unsupported source artifact owner: "
                + (owner == null ? "null" : owner.getClass().getName()));
      }
      ArtifactRoot root = source.getRoot();
      PathFragment execPath = source.getExecPath();
      if (!root.isSourceRoot()
          || root.getRoot().isAbsolute() != execPath.isAbsolute()
          || execPath.containsUplevelReferences()
          || (root.isExternal() && execPath.segmentCount() < 2)) {
        throw new IOException("Invalid source artifact root or execution path");
      }
      if (source.getPath().getFileSystem() != fileSystem) {
        throw new IOException("Source artifact belongs to another root or filesystem");
      }
      out.writeBoolean(root.isExternal());
      out.writeBoolean(root.getRoot().isAbsolute());
      if (!root.getRoot().isAbsolute()) {
        writeText(out, root.getRoot().asPath().getPathString());
      }
      writeText(out, source.getExecPathString());
      if (identity || owner == ArtifactOwner.NULL_OWNER) {
        out.writeByte(0);
      } else {
        out.writeByte(1);
        // A fixed action envelope reuses the exact configured-target codec, including full options.
        // It is only serialized data, never a scheduled action or a graph node.
        writeBytes(
            out,
            ordinary.encodeKey(
                ActionLookupData.create((ConfiguredTargetKey) owner, 0), buffer.remaining() - 4));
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
    SkyKey result;
    int tag = in.readUnsignedByte();
    if (tag == 0) {
      result = ordinary.decodeKey(readBytes(in));
    } else if (tag == 1) {
      try {
        boolean external = readBoolean(in);
        Root root;
        if (readBoolean(in)) {
          root = Root.absoluteRoot(fileSystem);
        } else {
          PathFragment path = readPath(in);
          if (!path.isAbsolute()) {
            throw new IOException("Source artifact root must be absolute");
          }
          root = Root.fromPath(fileSystem.getPath(path));
        }
        PathFragment execPath = readPath(in);
        if (root.isAbsolute() != execPath.isAbsolute()
            || execPath.containsUplevelReferences()
            || (external && (root.isAbsolute() || execPath.segmentCount() < 2))) {
          throw new IOException("Invalid source artifact execution path");
        }
        ArtifactOwner owner;
        int ownerTag = in.readUnsignedByte();
        if (ownerTag == 0) {
          owner = ArtifactOwner.NULL_OWNER;
        } else if (ownerTag == 1) {
          SkyKey decoded = ordinary.decodeKey(readBytes(in));
          if (!(decoded instanceof ActionLookupData action)
              || action.getActionIndex() != 0
              || !action.valueIsShareable()
              || !(action.getActionLookupKey() instanceof ConfiguredTargetKey)) {
            throw new IOException("Invalid source artifact owner envelope");
          }
          owner = action.getActionLookupKey();
        } else {
          throw new IOException("Unknown source artifact owner tag");
        }
        result =
            new SourceArtifact(
                external
                    ? ArtifactRoot.asExternalSourceRoot(root)
                    : ArtifactRoot.asSourceRoot(root),
                execPath,
                owner);
      } catch (IllegalArgumentException | IllegalStateException e) {
        throw new IOException("Invalid source artifact key", e);
      }
    } else {
      throw new IOException("Unknown source artifact key tag");
    }
    // The configured owner carries complete options whose memoization topology may legitimately
    // change when an equal configuration is interned. Its codec validates the checksum and all
    // fields; source paths and booleans above are checked independently of that representation.
    if (in.available() != 0) {
      throw new IOException("Trailing source artifact key data");
    }
    return result;
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    var buffer = output(VALUE, limit);
    var out = new DataOutputStream(buffer);
    if (value instanceof MissingArtifactValue missing) {
      out.writeByte(4);
      FailureDetail detail = Objects.requireNonNull(missing.getDetailedExitCode().getFailureDetail());
      if (detail.getSerializedSize() > buffer.remaining() - 4) {
        throw new IOException("Missing source artifact diagnostic exceeds budget");
      }
      out.writeInt(detail.getSerializedSize());
      detail.writeTo(out);
    } else if (value.getClass() == DIRECTORY_MTIME_CLASS) {
      out.writeByte(2);
      out.writeLong(((FileArtifactValue) value).getModifiedTime());
    } else if (value.getClass() == DIRECTORY_HASH_CLASS) {
      out.writeByte(3);
      byte[] digest = ((FileArtifactValue) value).getDigest();
      if (digest == null) {
        throw new IOException("Missing source directory digest");
      }
      writeBytes(out, digest);
    } else if (value instanceof FileArtifactValue file) {
      if (file.getClass() != REGULAR_FILE_CLASS || file.getDigest() == null || file.getSize() < 0) {
        throw new IOException("Unsupported source artifact metadata: " + file.getClass().getName());
      }
      out.writeByte(1);
      out.writeLong(file.getSize());
      writeBytes(out, file.getDigest());
      FileContentsProxy proxy = file.getContentsProxy();
      out.writeBoolean(proxy != null);
      if (proxy != null) {
        var metadata = proxy.toMetadataOnlyFileStatus(file.getSize());
        out.writeLong(metadata.getLastChangeTimeNanos());
        out.writeLong(metadata.getLastModifiedTimeNanos());
        out.writeLong(metadata.getNodeId());
      }
    } else {
      out.writeByte(0);
      writeBytes(out, ordinary.encodeValue(value, buffer.remaining() - 4));
    }
    return buffer.finish();
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    var in = input(VALUE, bytes);
    SkyValue result;
    int tag = in.readUnsignedByte();
    if (tag == 0) {
      result = ordinary.decodeValue(readBytes(in));
    } else if (tag == 1) {
      long size = in.readLong();
      if (size < 0) {
        throw new IOException("Negative source artifact size");
      }
      byte[] digest = readBytes(in);
      FileContentsProxy proxy =
          readBoolean(in)
              ? new FileContentsProxy(in.readLong(), in.readLong(), in.readLong())
              : null;
      result = FileArtifactValue.createForNormalFile(digest, proxy, size);
    } else if (tag == 2) {
      result = FileArtifactValue.createForDirectoryWithMtime(in.readLong());
    } else if (tag == 3) {
      result = FileArtifactValue.createForDirectoryWithHash(readBytes(in));
    } else if (tag == 4) {
      try {
        result = MissingArtifactValue.fromFailureDetail(FailureDetail.parseFrom(readBytes(in)));
      } catch (IllegalArgumentException e) {
        throw new IOException("Invalid missing source artifact diagnostic", e);
      }
    } else {
      throw new IOException("Unknown source artifact metadata tag");
    }
    if (in.available() != 0 || !Arrays.equals(bytes, encodeValue(result, bytes.length))) {
      throw new IOException("Noncanonical source artifact metadata");
    }
    return result;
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
      throw new IOException("Native artifact record exceeds ceiling");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC || in.readUnsignedByte() != kind) {
      throw new IOException("Unknown native artifact record format");
    }
    return in;
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    int value = in.readUnsignedByte();
    if (value > 1) {
      throw new IOException("Noncanonical native artifact boolean");
    }
    return value != 0;
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0 || length > in.available()) {
      throw new IOException("Invalid native artifact field length");
    }
    return in.readNBytes(length);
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

  private static PathFragment readPath(DataInputStream in) throws IOException {
    String text =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(readBytes(in)))
            .toString();
    PathFragment path = PathFragment.create(text);
    if (!path.getPathString().equals(text)) {
      throw new IOException("Noncanonical source artifact path");
    }
    return path;
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes;
    private int size;

    BoundedOutput(int maximumBytes) throws IOException {
      if (maximumBytes < 10) {
        throw new IOException("Native artifact record exceeds budget");
      }
      bytes = new byte[maximumBytes];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Native artifact record exceeds budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Native artifact record exceeds budget");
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
