// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStateType;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.cmdline.IgnoredSubdirectories;
import com.google.devtools.build.lib.cmdline.LabelSyntaxException;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.packages.BuildFileName;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.skyframe.ContainingPackageLookupValue;
import com.google.devtools.build.lib.skyframe.DirectoryListingKey;
import com.google.devtools.build.lib.skyframe.DirectoryListingStateValue;
import com.google.devtools.build.lib.skyframe.DirectoryListingValue;
import com.google.devtools.build.lib.skyframe.FileKey;
import com.google.devtools.build.lib.skyframe.IgnoredSubdirectoriesValue;
import com.google.devtools.build.lib.skyframe.PackageLookupValue;
import com.google.devtools.build.lib.skyframe.PrecomputedValue;
import com.google.devtools.build.lib.vfs.Dirent;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.ErrorTransienceValue;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * Exact filesystem observations for the disk graph, without live graph or filesystem read
 * callbacks.
 *
 * <p>Records are scoped to one explicitly identified graph runtime and filesystem. They preserve
 * the original observation (including absence, symlinks, timestamps and inode identity), never
 * restat during reconstruction. Native graph versions/dependencies still determine validity.
 * Package-boundary lookup observations preserve both success and diagnostic failures. Unsupported
 * values fail explicitly. In particular this codec does not yet cover packages, action values,
 * error/event wrappers or provider identities.
 *
 * <p>The ceiling bounds encoded records, not decoded Java allocation. A complete production graph
 * adapter must additionally account for decoded metadata, active nodes and escaping consumers.
 */
public final class NativeGraphMetadataCodec implements DiskBackedProcessableGraph.Codec {
  private static final int MAGIC = 0x53574631;
  private static final int KEY = 1;
  private static final int VALUE = 2;
  private static final int VERSION = 3;
  private static final Class<?> PACKAGE_LOOKUP_KEY_TYPE =
      ((SkyKey) PackageLookupValue.key(PackageIdentifier.EMPTY_PACKAGE_ID)).getClass();
  private static final Class<?> IGNORED_DIRECTORIES_KEY_TYPE =
      IgnoredSubdirectoriesValue.key().getClass();
  private final FileSystem fileSystem;
  private final UUID runtimeEpoch;
  private final int maximumBytes;

  public NativeGraphMetadataCodec(FileSystem fileSystem, UUID runtimeEpoch, int maximumBytes) {
    this.fileSystem = Objects.requireNonNull(fileSystem);
    this.runtimeEpoch = Objects.requireNonNull(runtimeEpoch);
    if (maximumBytes < 64 || maximumBytes > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Native metadata record ceiling must be 64B..16MiB");
    }
    this.maximumBytes = maximumBytes;
  }

  @Override
  public String formatId() {
    return "native-filesystem-observations-v3:" + runtimeEpoch;
  }

  @Override
  public byte[] encodeKey(SkyKey key, int limit) throws IOException {
    return encode(KEY, limit, out -> writeKey(out, key));
  }

  private void writeKey(DataOutputStream out, SkyKey key) throws IOException {
    if (key == ErrorTransienceValue.KEY) {
      out.writeByte(0);
    } else if (key instanceof RootedPath path) {
      out.writeByte(1);
      writePath(out, path);
    } else if (key instanceof FileKey file) {
      out.writeByte(2);
      writePath(out, file.argument());
    } else if (key instanceof DirectoryListingStateValue.Key directory) {
      out.writeByte(3);
      writePath(out, directory.argument());
    } else if (key instanceof DirectoryListingKey directory) {
      out.writeByte(4);
      writePath(out, directory.argument());
    } else if (key.getClass() == PACKAGE_LOOKUP_KEY_TYPE) {
      out.writeByte(5);
      writePackage(out, (PackageIdentifier) key.argument());
    } else if (key.getClass() == ContainingPackageLookupValue.Key.class) {
      out.writeByte(6);
      writePackage(out, (PackageIdentifier) key.argument());
    } else if (key.getClass() == IGNORED_DIRECTORIES_KEY_TYPE) {
      out.writeByte(7);
      writeRepository(out, (RepositoryName) key.argument());
    } else if (key.equals(PrecomputedValue.PATH_PACKAGE_LOCATOR.getKey())) {
      out.writeByte(8);
    } else {
      throw new IOException("Unsupported native metadata key: " + key.getClass().getName());
    }
  }

  @Override
  public SkyKey decodeKey(byte[] bytes) throws IOException {
    return decode(
        KEY,
        bytes,
        in ->
            switch (in.readUnsignedByte()) {
              case 0 -> ErrorTransienceValue.KEY;
              case 1 -> FileStateValue.key(readPath(in));
              case 2 -> FileValue.key(readPath(in));
              case 3 -> DirectoryListingStateValue.key(readPath(in));
              case 4 -> DirectoryListingValue.key(readPath(in));
              case 5 -> PackageLookupValue.key(readPackage(in));
              case 6 -> ContainingPackageLookupValue.key(readPackage(in));
              case 7 -> IgnoredSubdirectoriesValue.key(readRepository(in));
              case 8 -> PrecomputedValue.PATH_PACKAGE_LOCATOR.getKey();
              default -> throw new IOException("Unknown native metadata key tag");
            });
  }

  @Override
  public byte[] encodeValue(SkyValue value, int limit) throws IOException {
    return encode(VALUE, limit, out -> writeValue(out, value));
  }

  private void writeValue(DataOutputStream out, SkyValue value) throws IOException {
    if (value == FileStateValue.NONEXISTENT_FILE_STATE_NODE) {
      out.writeByte(0);
    } else if (value == FileStateValue.DIRECTORY_FILE_STATE_NODE) {
      out.writeByte(1);
    } else if (value instanceof FileStateValue.RegularFileStateValueWithDigest file) {
      out.writeByte(2);
      writeSize(out, file.getSize());
      out.writeInt(file.getDigest().length);
      out.write(file.getDigest());
    } else if (value instanceof FileStateValue.RegularFileStateValueWithContentsProxy file) {
      out.writeByte(3);
      writeSize(out, file.getSize());
      writeProxy(out, file.getContentsProxy());
    } else if (value instanceof FileStateValue.SpecialFileStateValue special) {
      out.writeByte(4);
      writeProxy(out, special.getContentsProxy());
    } else if (value instanceof FileStateValue.SymlinkFileStateValue symlink) {
      out.writeByte(5);
      writeText(out, symlink.getSymlinkTarget().getPathString());
    } else if (value instanceof DirectoryListingStateValue directory) {
      out.writeByte(6);
      writeDirents(out, directory);
    } else if (value instanceof DirectoryListingValue.RegularDirectoryListingValue directory) {
      out.writeByte(7);
      writeDirents(out, directory.getDirectoryListingStateValue());
    } else if (value instanceof DirectoryListingValue.DifferentRealPathDirectoryListingValue dir) {
      out.writeByte(8);
      writePath(out, dir.getRealDirRootedPath());
      writeDirents(out, dir.getDirectoryListingStateValue());
    } else if (value == ErrorTransienceValue.INSTANCE) {
      out.writeByte(9);
    } else if (value instanceof FileValue file && wrapperTag(file) != 0) {
      int tag = wrapperTag(file);
      out.writeByte(tag);
      writePath(out, file.realRootedPath(null));
      FileStateValue state = file.realFileStateValue();
      if (state.getType() == FileStateType.SYMLINK) {
        throw new IOException("Resolved native file state is still a symlink");
      }
      writeValue(out, state);
      if (tag >= 12) {
        writePaths(out, file.logicalChainDuringResolution(null));
      }
      if ((tag & 1) != 0) {
        writeText(out, file.getUnresolvedLinkTarget().getPathString());
      }
      if (tag >= 14) {
        writePaths(out, file.pathToUnboundedAncestorSymlinkExpansionChain());
        writePaths(out, file.unboundedAncestorSymlinkExpansionChain());
      }
    } else if (value.getClass() == PackageLookupValue.SuccessfulPackageLookupValue.class) {
      var lookup = (PackageLookupValue) value;
      out.writeByte(16);
      writeRoot(out, lookup.getRoot());
      writeText(out, lookup.getBuildFileName().name());
    } else if (value == PackageLookupValue.NO_BUILD_FILE_VALUE) {
      out.writeByte(17);
    } else if (value == PackageLookupValue.DELETED_PACKAGE_VALUE) {
      out.writeByte(18);
    } else if (value == PackageLookupValue.DELETED_BY_BAZELIGNORE_VALUE) {
      out.writeByte(19);
    } else if (value == PackageLookupValue.DELETED_BY_REPO_BAZEL_VALUE) {
      out.writeByte(20);
    } else if (value.getClass() == PackageLookupValue.InvalidNamePackageLookupValue.class) {
      out.writeByte(21);
      writeText(out, ((PackageLookupValue) value).getErrorMsg());
    } else if (value.getClass() == PackageLookupValue.NoRepositoryPackageLookupValue.class) {
      var lookup = (PackageLookupValue.NoRepositoryPackageLookupValue) value;
      out.writeByte(22);
      writeRepository(out, lookup.getRepositoryName());
      writeText(out, lookup.getReason());
    } else if (value.getClass() == ContainingPackageLookupValue.ContainingPackage.class) {
      var lookup = (ContainingPackageLookupValue) value;
      out.writeByte(23);
      writePackage(out, lookup.getContainingPackageName());
      writeRoot(out, lookup.getContainingPackageRoot());
    } else if (value == ContainingPackageLookupValue.NONE) {
      out.writeByte(24);
    } else if (value.getClass() == ContainingPackageLookupValue.NoContainingPackage.class) {
      out.writeByte(25);
      writeText(out, ((ContainingPackageLookupValue) value).getReasonForNoContainingPackage());
    } else if (value instanceof PrecomputedValue precomputed
        && precomputed.get() instanceof PathPackageLocator locator) {
      out.writeByte(26);
      out.writeBoolean(locator.getOutputBase() != null);
      if (locator.getOutputBase() != null) {
        writeRoot(out, Root.fromPath(locator.getOutputBase()));
      }
      out.writeInt(locator.getPathEntries().size());
      for (Root root : locator.getPathEntries()) {
        writeRoot(out, root);
      }
      out.writeInt(locator.getBuildFilesByPriority().size());
      for (BuildFileName name : locator.getBuildFilesByPriority()) {
        writeText(out, name.name());
      }
    } else if (value.getClass() == IgnoredSubdirectoriesValue.class) {
      out.writeByte(27);
      IgnoredSubdirectories ignored =
          ((IgnoredSubdirectoriesValue) value).asIgnoredSubdirectories();
      writeFragments(out, ignored.prefixes());
      out.writeInt(ignored.patterns().size());
      for (String pattern : ignored.patterns()) {
        writeText(out, pattern);
      }
      writeFragments(out, ignored.traversalExclusions());
    } else {
      throw new IOException("Unsupported native metadata value: " + value.getClass().getName());
    }
  }

  @Override
  public SkyValue decodeValue(byte[] bytes) throws IOException {
    return decode(VALUE, bytes, in -> readValue(in, true));
  }

  private SkyValue readValue(DataInputStream in, boolean allowWrappers) throws IOException {
    int tag = in.readUnsignedByte();
    if (!allowWrappers && tag > 4) {
      throw new IOException("Invalid resolved native file state");
    }
    return switch (tag) {
      case 0 -> FileStateValue.NONEXISTENT_FILE_STATE_NODE;
      case 1 -> FileStateValue.DIRECTORY_FILE_STATE_NODE;
      case 2 -> new FileStateValue.RegularFileStateValueWithDigest(readSize(in), readBytes(in));
      case 3 ->
          new FileStateValue.RegularFileStateValueWithContentsProxy(readSize(in), readProxy(in));
      case 4 -> new FileStateValue.SpecialFileStateValue(readProxy(in));
      case 5 -> new FileStateValue.SymlinkFileStateValue(readFragment(in));
      case 6 -> readDirents(in);
      case 7 -> new DirectoryListingValue.RegularDirectoryListingValue(readDirents(in));
      case 8 ->
          new DirectoryListingValue.DifferentRealPathDirectoryListingValue(
              readPath(in), readDirents(in));
      case 9 -> ErrorTransienceValue.INSTANCE;
      case 10, 11, 12, 13, 14, 15 -> readFileWrapper(in, tag);
      case 16 -> PackageLookupValue.success(readRoot(in), BuildFileName.valueOf(in.readUTF()));
      case 17 -> PackageLookupValue.NO_BUILD_FILE_VALUE;
      case 18 -> PackageLookupValue.DELETED_PACKAGE_VALUE;
      case 19 -> PackageLookupValue.DELETED_BY_BAZELIGNORE_VALUE;
      case 20 -> PackageLookupValue.DELETED_BY_REPO_BAZEL_VALUE;
      case 21 -> PackageLookupValue.invalidPackageName(in.readUTF());
      case 22 -> PackageLookupValue.repositoryNotFound(readRepository(in), in.readUTF());
      case 23 -> ContainingPackageLookupValue.withContainingPackage(readPackage(in), readRoot(in));
      case 24 -> ContainingPackageLookupValue.NONE;
      case 25 -> ContainingPackageLookupValue.noContainingPackage(in.readUTF());
      case 26 -> new PrecomputedValue(readLocator(in));
      case 27 -> readIgnored(in);
      default -> throw new IOException("Unknown native metadata value tag");
    };
  }

  private static int wrapperTag(FileValue value) {
    // Exact classes prevent silently discarding a future subclass's additional observations.
    Class<?> type = value.getClass();
    if (type == FileValue.DifferentRealPathFileValueWithoutStoredChain.class) {
      return 10;
    }
    if (type == FileValue.SymlinkFileValueWithoutStoredChain.class) {
      return 11;
    }
    if (type == FileValue.DifferentRealPathFileValueWithStoredChain.class) {
      return 12;
    }
    if (type == FileValue.SymlinkFileValueWithStoredChain.class) {
      return 13;
    }
    if (type == FileValue.DifferentRealPathFileValueWithUnboundedAncestorExpansion.class) {
      return 14;
    }
    if (type == FileValue.SymlinkFileValueWithUnboundedAncestorExpansion.class) {
      return 15;
    }
    return 0;
  }

  private FileValue readFileWrapper(DataInputStream in, int tag) throws IOException {
    RootedPath realPath = readPath(in);
    FileStateValue state = (FileStateValue) readValue(in, false);
    ImmutableList<RootedPath> chain = tag >= 12 ? readPaths(in) : ImmutableList.of();
    PathFragment target = (tag & 1) != 0 ? readFragment(in) : null;
    return switch (tag) {
      case 10 -> new FileValue.DifferentRealPathFileValueWithoutStoredChain(realPath, state);
      case 11 -> new FileValue.SymlinkFileValueWithoutStoredChain(realPath, state, target);
      case 12 -> new FileValue.DifferentRealPathFileValueWithStoredChain(realPath, state, chain);
      case 13 -> new FileValue.SymlinkFileValueWithStoredChain(realPath, state, chain, target);
      case 14 ->
          new FileValue.DifferentRealPathFileValueWithUnboundedAncestorExpansion(
              realPath, state, chain, readPaths(in), readPaths(in));
      case 15 ->
          new FileValue.SymlinkFileValueWithUnboundedAncestorExpansion(
              realPath, state, chain, target, readPaths(in), readPaths(in));
      default -> throw new IOException("Unknown native file wrapper tag");
    };
  }

  private void writePaths(DataOutputStream out, ImmutableList<RootedPath> paths)
      throws IOException {
    out.writeInt(paths.size());
    for (RootedPath path : paths) {
      writePath(out, path);
    }
  }

  private ImmutableList<RootedPath> readPaths(DataInputStream in) throws IOException {
    int count = in.readInt();
    if (count < 0 || count > in.available() / 3) {
      throw new IOException("Invalid native path chain count");
    }
    var paths = ImmutableList.<RootedPath>builderWithExpectedSize(count);
    for (int i = 0; i < count; i++) {
      paths.add(readPath(in));
    }
    return paths.build();
  }

  @Override
  public byte[] encodeVersion(Version version, int limit) throws IOException {
    return encode(
        VERSION,
        limit,
        out -> {
          if (version == Version.minimal()) {
            out.writeByte(0);
          } else if (version == Version.constant()) {
            out.writeByte(1);
          } else if (version instanceof IntVersion integer) {
            out.writeByte(2);
            out.writeLong(integer.getVal());
          } else {
            throw new IOException(
                "Unsupported native graph version: " + version.getClass().getName());
          }
        });
  }

  @Override
  public Version decodeVersion(byte[] bytes) throws IOException {
    return decode(
        VERSION,
        bytes,
        in ->
            switch (in.readUnsignedByte()) {
              case 0 -> Version.minimal();
              case 1 -> Version.constant();
              case 2 -> IntVersion.of(in.readLong());
              default -> throw new IOException("Unknown native graph version tag");
            });
  }

  private void writePath(DataOutputStream out, RootedPath path) throws IOException {
    writeRoot(out, path.getRoot());
    writeText(out, path.getRootRelativePath().getPathString());
  }

  private void writeRoot(DataOutputStream out, Root root) throws IOException {
    if (root.isAbsolute()
        ? !root.equals(Root.absoluteRoot(fileSystem))
        : root.asPath().getFileSystem() != fileSystem) {
      throw new IOException("Native metadata path belongs to another filesystem");
    }
    out.writeBoolean(root.isAbsolute());
    if (!root.isAbsolute()) {
      writeText(out, root.asPath().getPathString());
    }
  }

  private Root readRoot(DataInputStream in) throws IOException {
    if (readBoolean(in)) {
      return Root.absoluteRoot(fileSystem);
    }
    PathFragment rootPath = readFragment(in);
    if (!rootPath.isAbsolute()) {
      throw new IOException("Native metadata root is not absolute");
    }
    return Root.fromPath(fileSystem.getPath(rootPath));
  }

  private RootedPath readPath(DataInputStream in) throws IOException {
    Root root = readRoot(in);
    PathFragment relative = readFragment(in);
    if (root.isAbsolute() != relative.isAbsolute() || relative.containsUplevelReferences()) {
      throw new IOException("Noncanonical native metadata rooted path");
    }
    return RootedPath.toRootedPath(root, relative);
  }

  private static boolean readBoolean(DataInputStream in) throws IOException {
    int value = in.readUnsignedByte();
    if (value > 1) {
      throw new IOException("Invalid native metadata boolean");
    }
    return value != 0;
  }

  private static void writeRepository(DataOutputStream out, RepositoryName repo)
      throws IOException {
    writeText(out, repo.getName());
    out.writeBoolean(repo.isVisible());
    if (!repo.isVisible()) {
      writeText(out, repo.getContextRepoIfNotVisible().getName());
      writeText(out, repo.getDidYouMeanSuffix());
    }
  }

  private static RepositoryName readRepository(DataInputStream in) throws IOException {
    try {
      RepositoryName repo = RepositoryName.create(in.readUTF());
      return readBoolean(in)
          ? repo
          : repo.toNonVisible(RepositoryName.create(in.readUTF()), in.readUTF());
    } catch (LabelSyntaxException e) {
      throw new IOException("Invalid native metadata repository", e);
    }
  }

  private static void writePackage(DataOutputStream out, PackageIdentifier pkg) throws IOException {
    writeRepository(out, pkg.getRepository());
    writeText(out, pkg.getPackageFragment().getPathString());
  }

  private static PackageIdentifier readPackage(DataInputStream in) throws IOException {
    return PackageIdentifier.create(readRepository(in), readFragment(in));
  }

  private PathPackageLocator readLocator(DataInputStream in) throws IOException {
    Root output = readBoolean(in) ? readRoot(in) : null;
    if (output != null && output.isAbsolute()) {
      throw new IOException("Package locator output must be a concrete path");
    }
    int roots = readCount(in, 1);
    var entries = ImmutableList.<Root>builderWithExpectedSize(roots);
    for (int i = 0; i < roots; i++) {
      entries.add(readRoot(in));
    }
    int names = readCount(in, 2);
    var priority = ImmutableList.<BuildFileName>builderWithExpectedSize(names);
    for (int i = 0; i < names; i++) {
      priority.add(BuildFileName.valueOf(in.readUTF()));
    }
    return new PathPackageLocator(
        output == null ? null : output.asPath(), entries.build(), priority.build());
  }

  private static void writeFragments(DataOutputStream out, ImmutableSet<PathFragment> fragments)
      throws IOException {
    out.writeInt(fragments.size());
    for (PathFragment fragment : fragments) {
      writeText(out, fragment.getPathString());
    }
  }

  private static ImmutableSet<PathFragment> readFragments(DataInputStream in) throws IOException {
    int count = readCount(in, 2);
    var fragments = ImmutableSet.<PathFragment>builderWithExpectedSize(count);
    for (int i = 0; i < count; i++) {
      fragments.add(readFragment(in));
    }
    var result = fragments.build();
    if (result.size() != count) {
      throw new IOException("Duplicate ignored directory prefix");
    }
    return result;
  }

  private static IgnoredSubdirectoriesValue readIgnored(DataInputStream in) throws IOException {
    var prefixes = readFragments(in);
    int count = readCount(in, 2);
    var patterns = ImmutableList.<String>builderWithExpectedSize(count);
    for (int i = 0; i < count; i++) {
      patterns.add(in.readUTF());
    }
    var patternList = patterns.build();
    var exclusions = readFragments(in);
    // The native value factory intentionally treats exclusions-only input as EMPTY. It cannot
    // produce such a record, and accepting one would silently discard encoded observations.
    if (prefixes.isEmpty() && patternList.isEmpty() && !exclusions.isEmpty()) {
      throw new IOException("Ignored directory record contains only traversal exclusions");
    }
    return IgnoredSubdirectoriesValue.of(
        IgnoredSubdirectories.of(prefixes, patternList, exclusions));
  }

  private static int readCount(DataInputStream in, int minimumElementBytes) throws IOException {
    int count = in.readInt();
    if (count < 0 || count > in.available() / minimumElementBytes) {
      throw new IOException("Invalid native metadata collection size");
    }
    return count;
  }

  private static PathFragment readFragment(DataInputStream in) throws IOException {
    String text = in.readUTF();
    PathFragment fragment = PathFragment.create(text);
    if (!fragment.getPathString().equals(text)) {
      throw new IOException("Noncanonical native metadata path");
    }
    return fragment;
  }

  private static void writeProxy(DataOutputStream out, FileContentsProxy proxy) throws IOException {
    var metadata = proxy.toMetadataOnlyFileStatus(0);
    out.writeLong(metadata.getLastChangeTimeNanos());
    out.writeLong(metadata.getLastModifiedTimeNanos());
    out.writeLong(metadata.getNodeId());
  }

  private static FileContentsProxy readProxy(DataInputStream in) throws IOException {
    return new FileContentsProxy(in.readLong(), in.readLong(), in.readLong());
  }

  private static void writeDirents(DataOutputStream out, DirectoryListingStateValue value)
      throws IOException {
    out.writeInt(value.getDirents().size());
    for (Dirent dirent : value.getDirents()) {
      writeText(out, dirent.getName());
      out.writeByte(dirent.getType().ordinal());
    }
  }

  private static DirectoryListingStateValue readDirents(DataInputStream in) throws IOException {
    int count = in.readInt();
    // Even an empty name requires two UTF length bytes and one type byte. Bound before allocation.
    if (count < 0 || count > in.available() / 3) {
      throw new IOException("Invalid native directory entry count");
    }
    var entries = new ArrayList<Dirent>(count);
    String previous = null;
    for (int i = 0; i < count; i++) {
      String name = in.readUTF();
      int type = in.readUnsignedByte();
      if (type >= Dirent.Type.values().length
          || name.isEmpty()
          || name.equals(".")
          || name.equals("..")
          || name.indexOf('/') >= 0
          || (previous != null && previous.compareTo(name) >= 0)) {
        throw new IOException("Invalid or unordered native directory entry");
      }
      entries.add(new Dirent(name, Dirent.Type.values()[type]));
      previous = name;
    }
    return DirectoryListingStateValue.create(entries);
  }

  private static void writeSize(DataOutputStream out, long size) throws IOException {
    if (size < 0) {
      throw new IOException("Negative native file size");
    }
    out.writeLong(size);
  }

  private static long readSize(DataInputStream in) throws IOException {
    long size = in.readLong();
    if (size < 0) {
      throw new IOException("Negative native file size");
    }
    return size;
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int size = in.readInt();
    if (size < 0 || size > in.available()) {
      throw new IOException("Invalid native metadata byte count");
    }
    return in.readNBytes(size);
  }

  /** Modified UTF-8 compatible with readUTF, without writeUTF's extra growing scratch buffer. */
  private static void writeText(DataOutputStream out, String text) throws IOException {
    long bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      bytes += c >= 1 && c <= 127 ? 1 : c <= 2047 ? 2 : 3;
    }
    if (bytes > 65535) {
      throw new IOException("Native metadata string exceeds format limit");
    }
    out.writeShort((int) bytes);
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c >= 1 && c <= 127) {
        out.writeByte(c);
      } else if (c <= 2047) {
        out.writeByte(0xc0 | (c >> 6));
        out.writeByte(0x80 | (c & 63));
      } else {
        out.writeByte(0xe0 | (c >> 12));
        out.writeByte(0x80 | ((c >> 6) & 63));
        out.writeByte(0x80 | (c & 63));
      }
    }
  }

  private byte[] encode(int kind, int limit, Writer writer) throws IOException {
    if (limit <= 0 || limit > maximumBytes) {
      throw new IOException("Native metadata record limit exceeds codec ceiling");
    }
    var buffer = new LimitedOutput(limit);
    var out = new DataOutputStream(buffer);
    out.writeInt(MAGIC);
    out.writeByte(kind);
    out.writeLong(runtimeEpoch.getMostSignificantBits());
    out.writeLong(runtimeEpoch.getLeastSignificantBits());
    writer.write(out);
    return Arrays.copyOf(buffer.bytes, buffer.size);
  }

  private <T> T decode(int kind, byte[] bytes, Reader<T> reader) throws IOException {
    if (bytes.length > maximumBytes) {
      throw new IOException("Native metadata record exceeds codec ceiling");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC
        || in.readUnsignedByte() != kind
        || in.readLong() != runtimeEpoch.getMostSignificantBits()
        || in.readLong() != runtimeEpoch.getLeastSignificantBits()) {
      throw new IOException("Native metadata record kind or runtime epoch mismatch");
    }
    try {
      T result = reader.read(in);
      if (in.available() != 0) {
        throw new IOException("Trailing native metadata record bytes");
      }
      return result;
    } catch (IllegalArgumentException e) {
      throw new IOException("Invalid native metadata record", e);
    }
  }

  private interface Writer {
    void write(DataOutputStream out) throws IOException;
  }

  private interface Reader<T> {
    T read(DataInputStream in) throws IOException;
  }

  private static final class LimitedOutput extends OutputStream {
    final byte[] bytes;
    int size;

    LimitedOutput(int limit) {
      bytes = new byte[limit];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Native metadata record exceeds caller's budget");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Native metadata record exceeds caller's budget");
      }
      System.arraycopy(source, offset, bytes, size, length);
      size += length;
    }
  }
}
