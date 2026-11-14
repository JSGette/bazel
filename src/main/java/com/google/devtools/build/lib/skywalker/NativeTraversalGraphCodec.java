// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.HasDigest;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ArtifactFunction.DirectoryArtifactTraversalRequest;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue.FileType;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue.GraphFile;
import com.google.devtools.build.lib.skyframe.RecursiveFilesystemTraversalValue.ResolvedFile;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.RootedPath;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Source-directory traversal keys and immutable values for the experimental graph.
 *
 * <p>Traversal artifacts are diagnostic representatives, not key identity. A value's ready, unowned
 * STABLE_ORDER nested-set DAG is encoded once per physical array/leaf, without flattening or native
 * graph callbacks. Ordered backward references preserve aliases within one value. Cross-value
 * sharing and total decoded-heap admission are separate gates; encoded, node, edge and depth
 * ceilings fail explicitly. Unknown leaf implementations, metadata, owners and noncanonical shapes
 * fail closed.
 */
public final class NativeTraversalGraphCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53575431;
  private static final int KEY = 1;
  private static final int VALUE = 2;
  private static final int MAX_DEPTH = 1024;
  private final NativeArtifactGraphCodec ordinary;
  private final int maximumBytes;

  public NativeTraversalGraphCodec(NativeArtifactGraphCodec ordinary, int maximumBytes) {
    this.ordinary = Objects.requireNonNull(ordinary);
    if (maximumBytes < 256 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Traversal ceiling must be 256B..16MiB");
    }
    this.maximumBytes = maximumBytes;
  }

  @Override
  public String formatId() {
    return "native-source-traversal-v1:" + ordinary.formatId();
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
    if (key instanceof DirectoryArtifactTraversalRequest request) {
      if (!(request.graphDiagnosticArtifact() instanceof SourceArtifact)) {
        throw new IOException("Only source-artifact traversal diagnostics are supported");
      }
      out.writeByte(identity ? 2 : 1);
      writeBytes(out, ordinary.encodeKeyIdentity(request.graphRoot(), buffer.remaining() - 4));
      out.writeBoolean(request.graphSkipsTestingForSubpackage());
      if (!identity) {
        writeBytes(
            out, ordinary.encodeKey(request.graphDiagnosticArtifact(), buffer.remaining() - 4));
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
      RootedPath root = readRootedPath(in);
      boolean skip = readBoolean(in);
      SkyKey diagnostic = ordinary.decodeKey(readBytes(in));
      if (!(diagnostic instanceof SourceArtifact artifact)) {
        throw new IOException("Invalid traversal diagnostic artifact");
      }
      result = DirectoryArtifactTraversalRequest.forGraph(root, skip, artifact);
    } else {
      // Canonical identities are deliberately not full diagnostic representatives.
      throw new IOException("Unknown traversal key tag or identity-only record");
    }
    requireEnd(in);
    return result;
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    var buffer = output(VALUE, limit);
    var out = new DataOutputStream(buffer);
    if (!(value instanceof RecursiveFilesystemTraversalValue traversal)) {
      out.writeByte(0);
      writeBytes(out, ordinary.encodeValue(value, buffer.remaining() - 4));
      return buffer.finish();
    }
    out.writeByte(1);
    NestedSet<ResolvedFile> paths = traversal.getTransitiveFiles();
    if (paths.getOrder() != Order.STABLE_ORDER || paths.getOwner() != null || !paths.isReady()) {
      throw new IOException("Unsupported traversal nested-set order, owner or pending storage");
    }
    Object top = paths.getChildren();
    Dag dag = new Dag(Math.min(limit, maximumBytes));
    dag.visit(top);
    if (traversal.getResolvedRoot().isPresent()) {
      dag.visit(traversal.getResolvedRoot().get());
    }
    out.writeInt(dag.nodes.size());
    for (Object node : dag.nodes) {
      if (node instanceof Object[] array) {
        out.writeByte(0);
        out.writeInt(array.length);
        for (Object child : array) {
          out.writeInt(dag.ids.get(child));
        }
      } else {
        out.writeByte(1);
        writeFile(out, buffer, (ResolvedFile) node);
      }
    }
    out.writeInt(dag.ids.get(top));
    out.writeInt(traversal.getResolvedRoot().map(dag.ids::get).orElse(-1));
    return buffer.finish();
  }

  /** Bounded iterative postorder: no recursion and no repeated traversal of a shared subgraph. */
  private static final class Dag {
    final IdentityHashMap<Object, Integer> ids = new IdentityHashMap<>();
    final List<Object> nodes = new ArrayList<>();
    final int nodeLimit;
    final int edgeLimit;
    int edges;

    Dag(int bytes) {
      nodeLimit = Math.min(100000, bytes / 8);
      edgeLimit = bytes / 4;
    }

    void visit(Object root) throws IOException {
      if (ids.containsKey(root)) {
        return;
      }
      ArrayDeque<Frame> stack = new ArrayDeque<>();
      push(root, stack);
      while (!stack.isEmpty()) {
        Frame frame = stack.peek();
        if (frame.node instanceof Object[] array && frame.next < array.length) {
          Object child = array[frame.next++];
          Integer previous = ids.get(child);
          if (previous == null) {
            push(child, stack);
          } else if (previous < 0) {
            throw new IOException("Cyclic traversal DAG");
          }
        } else {
          ids.put(frame.node, nodes.size());
          nodes.add(frame.node);
          stack.pop();
        }
      }
    }

    private void push(Object node, ArrayDeque<Frame> stack) throws IOException {
      if (ids.size() >= nodeLimit || stack.size() >= MAX_DEPTH) {
        throw new IOException("Traversal DAG node/depth ceiling exceeded");
      }
      if (node instanceof Object[] array) {
        if (array.length == 1
            || (array.length == 0 && !stack.isEmpty())
            || array.length > edgeLimit - edges) {
          throw new IOException("Invalid traversal DAG arity or edge ceiling");
        }
        edges += array.length;
        IdentityHashMap<Object, Boolean> branches = new IdentityHashMap<>();
        HashSet<Object> leaves = new HashSet<>();
        for (Object child : array) {
          if (child instanceof Object[]) {
            if (branches.put(child, true) != null) {
              throw new IOException(
                  "Repeated branch occurrence is outside the traversal codec shape");
            }
          } else if (!leaves.add(child)) {
            throw new IOException("Duplicate equal singleton traversal occurrence");
          }
        }
      } else if (node instanceof ResolvedFile file) {
        try {
          RecursiveFilesystemTraversalValue.graphFile(file);
        } catch (IllegalArgumentException e) {
          throw new IOException("Unsupported traversal leaf", e);
        }
      } else {
        throw new IOException("Unknown traversal DAG member");
      }
      ids.put(node, -1);
      stack.push(new Frame(node));
    }
  }

  private static final class Frame {
    final Object node;
    int next;

    Frame(Object node) {
      this.node = node;
    }
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    var in = input(VALUE, bytes);
    int tag = in.readUnsignedByte();
    if (tag == 0) {
      SkyValue result = ordinary.decodeValue(readBytes(in));
      requireEnd(in);
      return result;
    }
    if (tag != 1) {
      throw new IOException("Unknown traversal value tag");
    }
    int count = in.readInt();
    if (count <= 0 || count > Math.min(100000, bytes.length / 8)) {
      throw new IOException("Invalid traversal DAG node count");
    }
    List<NestedSet<ResolvedFile>> sets = new ArrayList<>(count);
    List<Object> nodes = new ArrayList<>(count);
    int[] depth = new int[count];
    boolean[] referenced = new boolean[count];
    int edges = 0;
    try {
      for (int index = 0; index < count; index++) {
        int kind = in.readUnsignedByte();
        if (kind == 1) {
          ResolvedFile file = readFile(in);
          nodes.add(file);
          sets.add(NestedSetBuilder.<ResolvedFile>stableOrder().add(file).buildUnowned());
          depth[index] = 1;
        } else if (kind == 0) {
          int arity = in.readInt();
          if (arity < 0
              || arity == 1
              || arity > in.available() / 4
              || arity > bytes.length / 4 - edges) {
            throw new IOException("Invalid traversal DAG branch arity");
          }
          edges += arity;
          Object[] expected = new Object[arity];
          var builder = NestedSetBuilder.<ResolvedFile>stableOrder();
          for (int child = 0; child < arity; child++) {
            int reference = in.readInt();
            if (reference < 0 || reference >= index || sets.get(reference).isEmpty()) {
              throw new IOException("Traversal DAG requires nonempty backward references");
            }
            expected[child] = nodes.get(reference);
            referenced[reference] = true;
            builder.addTransitive(sets.get(reference));
            depth[index] = Math.max(depth[index], depth[reference] + 1);
          }
          if (depth[index] > MAX_DEPTH) {
            throw new IOException("Traversal DAG depth ceiling exceeded");
          }
          NestedSet<ResolvedFile> set = builder.buildUnowned();
          Object rebuilt = set.getChildren();
          // Builder normalization is permitted only when it preserves the exact ordered graph.
          // In particular duplicate equal singleton leaves or repeated branches must not collapse.
          if (!(rebuilt instanceof Object[] actual) || actual.length != arity) {
            throw new IOException("Noncanonical traversal DAG branch");
          }
          for (int child = 0; child < arity; child++) {
            if (actual[child] != expected[child]) {
              throw new IOException("Traversal builder changed ordered child identity");
            }
          }
          nodes.add(rebuilt);
          sets.add(set);
        } else {
          throw new IOException("Unknown traversal DAG node tag");
        }
      }
      int top = in.readInt();
      int root = in.readInt();
      if (top < 0
          || top >= count
          || root < -1
          || root >= count
          || (root >= 0 && !(nodes.get(root) instanceof ResolvedFile))) {
        throw new IOException("Invalid traversal root references");
      }
      referenced[top] = true;
      if (root >= 0) {
        referenced[root] = true;
      }
      for (boolean reachable : referenced) {
        // Backward-only references prohibit cycles: every non-root must be referenced by a later
        // node, so this also rejects disconnected allocation-only subgraphs.
        if (!reachable) {
          throw new IOException("Unreachable traversal DAG node");
        }
      }
      RecursiveFilesystemTraversalValue result =
          RecursiveFilesystemTraversalValue.forGraph(
              root < 0 ? Optional.empty() : Optional.of((ResolvedFile) nodes.get(root)),
              sets.get(top));
      requireEnd(in);
      return result;
    } catch (IllegalArgumentException | IllegalStateException e) {
      throw new IOException("Invalid traversal value", e);
    }
  }

  private void writeFile(DataOutputStream out, BoundedOutput buffer, ResolvedFile file)
      throws IOException {
    GraphFile fields = RecursiveFilesystemTraversalValue.graphFile(file);
    out.writeByte(
        switch (fields.type()) {
          case FILE -> 1;
          case DIRECTORY -> 2;
          case SYMLINK_TO_FILE -> 3;
          case SYMLINK_TO_DIRECTORY -> 4;
          case DANGLING_SYMLINK -> 5;
          case NONEXISTENT -> throw new IOException("Nonexistent traversal leaf");
        });
    writeBytes(out, ordinary.encodeKey(fields.path(), buffer.remaining() - 4));
    if (fields.target() != null) {
      writeBytes(out, ordinary.encodeKey(fields.target(), buffer.remaining() - 4));
    }
    if (fields.linkValue() != null) {
      writeText(out, fields.linkValue().getPathString());
    }
    HasDigest metadata = fields.metadata();
    if (metadata instanceof HasDigest.ByteStringDigest digest) {
      out.writeByte(1);
      writeBytes(out, digest.getDigest());
    } else if (metadata instanceof FileStateValue || metadata instanceof FileArtifactValue) {
      out.writeByte(2);
      writeBytes(out, ordinary.encodeValue((SkyValue) metadata, buffer.remaining() - 4));
    } else {
      throw new IOException("Unsupported traversal metadata implementation");
    }
  }

  private ResolvedFile readFile(DataInputStream in) throws IOException {
    int tag = in.readUnsignedByte();
    FileType type =
        switch (tag) {
          case 1 -> FileType.FILE;
          case 2 -> FileType.DIRECTORY;
          case 3 -> FileType.SYMLINK_TO_FILE;
          case 4 -> FileType.SYMLINK_TO_DIRECTORY;
          case 5 -> FileType.DANGLING_SYMLINK;
          default -> throw new IOException("Unknown traversal leaf type");
        };
    RootedPath path = readRootedPath(in);
    RootedPath target = tag == 3 || tag == 4 ? readRootedPath(in) : null;
    PathFragment link = tag >= 3 ? readPath(in) : null;
    HasDigest metadata;
    int metadataTag = in.readUnsignedByte();
    if (metadataTag == 1) {
      metadata = new HasDigest.ByteStringDigest(readBytes(in));
    } else if (metadataTag == 2) {
      SkyValue decoded = ordinary.decodeValue(readBytes(in));
      if (!(decoded instanceof FileStateValue) && !(decoded instanceof FileArtifactValue)) {
        throw new IOException("Invalid traversal file metadata");
      }
      metadata = (HasDigest) decoded;
    } else {
      throw new IOException("Unknown traversal metadata tag");
    }
    return RecursiveFilesystemTraversalValue.graphFile(
        new GraphFile(type, path, target, link, metadata));
  }

  private RootedPath readRootedPath(DataInputStream in) throws IOException {
    SkyKey key = ordinary.decodeKey(readBytes(in));
    if (!(key instanceof RootedPath path)) {
      throw new IOException("Traversal path is not a filesystem observation identity");
    }
    return path;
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
      throw new IOException("Traversal record exceeds ceiling");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC || in.readUnsignedByte() != kind) {
      throw new IOException("Unknown traversal record format");
    }
    return in;
  }

  private static void requireEnd(DataInputStream in) throws IOException {
    if (in.available() != 0) {
      throw new IOException("Trailing traversal record data");
    }
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    int value = in.readUnsignedByte();
    if (value > 1) {
      throw new IOException("Noncanonical traversal boolean");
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
      throw new IOException("Invalid traversal field length");
    }
    return in.readNBytes(length);
  }

  private static void writeText(DataOutputStream out, String text) throws IOException {
    ByteBuffer bytes =
        StandardCharsets.UTF_8
            .newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text));
    out.writeInt(bytes.remaining());
    while (bytes.hasRemaining()) {
      out.writeByte(bytes.get());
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
      throw new IOException("Noncanonical traversal link path");
    }
    return path;
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes;
    private int size;

    BoundedOutput(int limit) throws IOException {
      if (limit < 16) {
        throw new IOException("Traversal record exceeds budget");
      }
      bytes = new byte[limit];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Traversal record exceeds budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Traversal record exceeds budget");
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
