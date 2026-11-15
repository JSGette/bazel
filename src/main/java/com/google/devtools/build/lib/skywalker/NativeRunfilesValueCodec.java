// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.collection;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.count;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.enumValue;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.readBoolean;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.typed;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.RunfilesArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.Artifact.UnresolvedSymlinkArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.RunfilesArtifactValue;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesSupport.RunfilesTreeImpl;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.RunfileSymlinksMode;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Disabled serialization prerequisite for a finite, materialized native runfiles result.
 *
 * <p>This class has no pager or executor hookup. It neither proves cross-value lifetime ownership
 * nor reclaims the Runfiles tree also retained by analysis/actions. One operation preserves DAG
 * aliases and SymlinkEntry identity; it does not promise cross-page identity. Foreign owners use
 * complete bounded native options snapshots, not a graph lookup or a cache of original objects.
 * Native key/path interners retain their normal behavior.
 *
 * <p>Only exact native trees, default empty-file suppliers, ordinary source/derived inputs and
 * local regular metadata (including resolved symlinks to exact local regular files), and exact
 * unresolved symlink inputs are supported. Trees, filesets, custom suppliers, other nonordinary
 * input artifacts, unknown owners and other metadata fail closed. Inputs must be quiescent. Bytes
 * must be authenticated by the caller: this format header binds schema/runtime, not payload
 * integrity. Mapping expansion is admitted before invoking the native digest-computing constructor.
 * These are conservative declared structural allocations, not measured heap ownership.
 */
public final class NativeRunfilesValueCodec {
  private static final byte[] MAGIC = {'S', 'W', 'R', 'F', 4};
  private static final String FORMAT = "strict-native-runfiles-prerequisite-v4";
  private static final int HEADER_BYTES = MAGIC.length + 32;
  private static final Class<?> REGULAR_METADATA_CLASS =
      FileArtifactValue.createForNormalFile(new byte[0], null, 0).getClass();
  private static final Class<?> RESOLVED_METADATA_CLASS =
      FileArtifactValue.createFromExistingWithResolvedPath(
              FileArtifactValue.createForNormalFile(new byte[0], null, 0),
              PathFragment.create("/resolved"))
          .getClass();
  private static final Class<?> UNRESOLVED_METADATA_CLASS =
      FileArtifactValue.createForUnresolvedSymlinkForSerialization(
              "target", DigestHashFunction.SHA256.getHashFunction())
          .getClass();
  private final FileSystem fileSystem;
  private final RunfilesAdmissionProfile profile;
  private final SerializationLimits limits;
  private final int maximumRecordBytes;
  private final ObjectCodecRegistry registry;
  private final byte[] identity;

  public NativeRunfilesValueCodec(
      FileSystem fileSystem,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      SerializationLimits limits,
      int maximumRecordBytes) {
    this(
        fileSystem,
        optionClasses,
        runtimeIdentity,
        limits,
        maximumRecordBytes,
        RunfilesAdmissionProfile.TINY_V1);
  }

  public NativeRunfilesValueCodec(
      FileSystem fileSystem,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      SerializationLimits limits,
      int maximumRecordBytes,
      RunfilesAdmissionProfile profile) {
    this.profile = Objects.requireNonNull(profile);
    this.fileSystem = Objects.requireNonNull(fileSystem);
    this.limits = Objects.requireNonNull(limits);
    if (maximumRecordBytes < 256 || maximumRecordBytes > (64 << 20)) {
      throw new IllegalArgumentException("Invalid runfiles record limit");
    }
    // The legacy standalone tiny constructor had a separate 64 MiB record ceiling. Preserve
    // that API while enforcing the new wide profile's explicitly authenticated 4 MiB envelope.
    if (profile == RunfilesAdmissionProfile.WIDE_CENSUS_V1
        && maximumRecordBytes > profile.maximumRecordBytes()) {
      throw new IllegalArgumentException("Runfiles record limit exceeds selected wide profile");
    }
    SerializationLimits admitted = profile.serializationLimits();
    if (limits.maxObjects() > admitted.maxObjects()
        || limits.maxMemoEntries() > admitted.maxMemoEntries()
        || limits.maxDepth() > admitted.maxDepth()
        || limits.maxCollectionLength() > admitted.maxCollectionLength()
        || limits.maxCollectionEntries() > admitted.maxCollectionEntries()
        || limits.maxAllocationBytes() > admitted.maxAllocationBytes()) {
      throw new IllegalArgumentException("Runfiles serialization limits exceed selected profile");
    }
    this.maximumRecordBytes = maximumRecordBytes;
    var options = NativeBuildOptionsCodec.forSnapshots(optionClasses, runtimeIdentity);
    var builder =
        ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).computeChecksum(true);
    NativeAnalysisObjectCodecs.addTo(builder, options);
    for (Order order : Order.values()) {
      builder.addReferenceConstant(NestedSetBuilder.emptySet(order));
    }
    builder.addReferenceConstant(FileArtifactValue.RUNFILES_TREE_MARKER);
    builder.add(typed(RunfilesArtifact.class, this::writeArtifact, this::readArtifact));
    builder.add(
        typed(
            UnresolvedSymlinkArtifact.class,
            this::writeUnresolvedArtifact,
            this::readUnresolvedArtifact));
    builder.add(typed(SymlinkEntry.class, this::writeSymlink, this::readSymlink));
    builder.add(typed(Runfiles.class, this::writeRunfiles, this::readRunfiles));
    builder.add(typed(RunfilesTreeImpl.class, this::writeTree, this::readTree));
    builder.add(typed(FileContentsProxy.class, this::writeProxy, this::readProxy));
    builder.add(typed(FileArtifactValue.class, this::writeMetadata, this::readMetadata));
    builder.add(typed(RunfilesArtifactValue.class, this::writeRich, this::readRich));
    builder.add(typed(Envelope.class, this::writeEnvelope, this::readEnvelope));
    registry = builder.build();
    MessageDigest digest = sha256();
    hashText(digest, FORMAT);
    hashText(digest, profile.digest());
    hashText(digest, NativeAnalysisObjectCodecs.FORMAT);
    hashText(digest, options.formatId());
    hashText(digest, fileSystem.getClass().getName());
    hashText(digest, fileSystem.getDigestFunction().toString());
    digest.update(Objects.requireNonNull(registry.getChecksum()));
    identity = digest.digest();
  }

  public String formatId() {
    return FORMAT + ":" + HexFormat.of().formatHex(identity);
  }

  RunfilesAdmissionProfile profile() {
    return profile;
  }

  // Declared codec allocation admission only; this is not the retained native closure size.
  long declaredAllocationBytes() {
    return limits.maxAllocationBytes();
  }

  /** Operation-local scalar reservations; no codec/native objects survive through this record. */
  public record Measurement(
      int objects,
      int memoReservations,
      long collectionEntries,
      long allocationBytes,
      int peakDepth,
      int dagArrays,
      long dagEdges,
      long dagTypedChecks) {}

  record Decoded(ActionExecutionValue value, Measurement measurement) {}

  private static Measurement measurement(NativeAnalysisObjectCodecs.Operation operation) {
    var admission = operation.snapshot();
    var dag = operation.dagSnapshot();
    return new Measurement(
        admission.objects(),
        admission.memoReservations(),
        admission.collectionEntries(),
        admission.allocationBytes(),
        admission.peakDepth(),
        dag.arrays(),
        dag.elements(),
        dag.typedChecks());
  }

  public void write(ActionLookupData key, ActionExecutionValue value, OutputStream destination)
      throws SerializationException, IOException {
    writeMeasured(key, value, destination);
  }

  Measurement writeMeasured(
      ActionLookupData key, ActionExecutionValue value, OutputStream destination)
      throws SerializationException, IOException {
    if (!value.getDiscoveredModules().isEmpty()
        || !value.getAllTreeArtifactValues().isEmpty()
        || value.getAllFileValues().size() != 1
        || !(value.getRichArtifactData() instanceof RunfilesArtifactValue rich)) {
      throw invalid("Unsupported runfiles action result shape");
    }
    var output = value.getAllFileValues().entrySet().iterator().next();
    if (output.getKey().getClass() != RunfilesArtifact.class
        || output.getValue() != FileArtifactValue.RUNFILES_TREE_MARKER) {
      throw invalid("Runfiles output requires the exact native artifact and marker");
    }
    var envelope = new Envelope(key, (RunfilesArtifact) output.getKey(), rich);
    requireEnvelope(envelope);
    var limited = new LimitedOutput(destination, maximumRecordBytes);
    limited.write(MAGIC);
    limited.write(identity);
    var operation = NativeAnalysisObjectCodecs.operation(registry, fileSystem, limits, true);
    operation.serializeMemoizedToStream(envelope, limited, 256);
    return measurement(operation);
  }

  public ActionExecutionValue read(ActionLookupData expectedKey, byte[] record)
      throws SerializationException {
    return readMeasured(expectedKey, record).value();
  }

  Decoded readMeasured(ActionLookupData expectedKey, byte[] record) throws SerializationException {
    if (record == null || record.length < HEADER_BYTES || record.length > maximumRecordBytes) {
      throw invalid("Runfiles record length is outside its bound");
    }
    for (int i = 0; i < MAGIC.length; i++) {
      if (record[i] != MAGIC[i]) {
        throw invalid("Unknown runfiles record format");
      }
    }
    for (int i = 0; i < identity.length; i++) {
      if (record[MAGIC.length + i] != identity[i]) {
        throw invalid("Runfiles schema/runtime identity differs");
      }
    }
    var operation = NativeAnalysisObjectCodecs.operation(registry, fileSystem, limits, true);
    Object decoded = operation.deserializeMemoized(operation.copyInput(record, HEADER_BYTES));
    if (!(decoded instanceof Envelope envelope) || !envelope.key().equals(expectedKey)) {
      throw invalid("Runfiles envelope has the wrong root or action owner");
    }
    var value =
        ActionExecutionValue.create(
            ImmutableMap.of(envelope.artifact(), FileArtifactValue.RUNFILES_TREE_MARKER),
            ImmutableMap.of(),
            envelope.rich(),
            NestedSetBuilder.emptySet(Order.STABLE_ORDER));
    return new Decoded(value, measurement(operation));
  }

  private record Envelope(
      ActionLookupData key, RunfilesArtifact artifact, RunfilesArtifactValue rich) {}

  private static void requireEnvelope(Envelope value) throws SerializationException {
    if (value.key().valueIsShareable()
        || !value.artifact().getGeneratingActionKey().equals(value.key())
        || value.rich().getRunfilesTree().getClass() != RunfilesTreeImpl.class
        || !value.artifact().getExecPath().equals(value.rich().getRunfilesTree().getExecPath())) {
      throw invalid("Runfiles envelope owner, tree path or shareability mismatch");
    }
  }

  private void writeEnvelope(SerializationContext c, Envelope value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireEnvelope(value);
    c.serialize(value.key(), out);
    c.serialize(value.artifact(), out);
    c.serialize(FileArtifactValue.RUNFILES_TREE_MARKER, out);
    c.serialize(value.rich(), out);
  }

  private Envelope readEnvelope(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    var key = NativeAnalysisObjectCodecs.read(c, in, ActionLookupData.class);
    var artifact = NativeAnalysisObjectCodecs.read(c, in, RunfilesArtifact.class);
    if (c.deserialize(in) != FileArtifactValue.RUNFILES_TREE_MARKER) {
      throw invalid("Runfiles envelope marker differs");
    }
    var rich = NativeAnalysisObjectCodecs.read(c, in, RunfilesArtifactValue.class);
    admission(c).reserveBytes(40);
    var value = new Envelope(key, artifact, rich);
    requireEnvelope(value);
    // Charge the outer native value and its singleton output map before returning to read().
    admission(c).reserveObjects(3);
    admission(c).reserveBytes(160);
    return value;
  }

  private void writeArtifact(SerializationContext c, RunfilesArtifact value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireOutputPath(value.getRoot(), value.getExecPath());
    c.serialize(value.getRoot(), out);
    c.serialize(value.getExecPath(), out);
    c.serialize(value.getGeneratingActionKey(), out);
  }

  private RunfilesArtifact readArtifact(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    var root = NativeAnalysisObjectCodecs.read(c, in, ArtifactRoot.class);
    var path = NativeAnalysisObjectCodecs.read(c, in, PathFragment.class);
    var key = NativeAnalysisObjectCodecs.read(c, in, ActionLookupData.class);
    requireOutputPath(root, path);
    admission(c).reserveBytes(72);
    var result = RunfilesArtifact.create(root, path, key.getActionLookupKey());
    result.setGeneratingActionKey(key);
    return result;
  }

  private void requireOutputPath(ArtifactRoot root, PathFragment path)
      throws SerializationException {
    requirePath(path);
    if (root.isSourceRoot()
        || path.isAbsolute()
        || path.containsUplevelReferences()
        || !path.startsWith(root.getExecPath())
        || path.equals(root.getExecPath())) {
      throw invalid("Invalid runfiles artifact output path");
    }
  }

  private void writeUnresolvedArtifact(
      SerializationContext c, UnresolvedSymlinkArtifact value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireOutputPath(value.getRoot(), value.getExecPath());
    c.serialize(value.getRoot(), out);
    c.serialize(value.getExecPath(), out);
    c.serialize(value.getGeneratingActionKey(), out);
  }

  private UnresolvedSymlinkArtifact readUnresolvedArtifact(
      DeserializationContext c, CodedInputStream in) throws SerializationException, IOException {
    var root = NativeAnalysisObjectCodecs.read(c, in, ArtifactRoot.class);
    var path = NativeAnalysisObjectCodecs.read(c, in, PathFragment.class);
    var key = NativeAnalysisObjectCodecs.read(c, in, ActionLookupData.class);
    requireOutputPath(root, path);
    admission(c).reserveBytes(72);
    var result = UnresolvedSymlinkArtifact.create(root, path, key.getActionLookupKey());
    result.setGeneratingActionKey(key);
    return result;
  }

  private void writeSymlink(SerializationContext c, SymlinkEntry value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireLink(value.getPath(), value.getArtifact());
    c.serialize(value.getPath(), out);
    c.serialize(value.getArtifact(), out);
  }

  private SymlinkEntry readSymlink(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    var path = NativeAnalysisObjectCodecs.read(c, in, PathFragment.class);
    var artifact = NativeAnalysisObjectCodecs.read(c, in, Artifact.class);
    requireLink(path, artifact);
    admission(c).reserveBytes(32);
    // Do not intern or normalize: distinct equal-looking entries affect conflict resolution.
    return SymlinkEntry.fromSerialization(path, artifact);
  }

  private void requireLink(PathFragment path, Artifact artifact) throws SerializationException {
    requirePath(path);
    if (path.isAbsolute() || path.containsUplevelReferences() || path.isEmpty()) {
      throw invalid("Unsupported runfiles symlink path");
    }
    requireInput(artifact);
  }

  private void writeRunfiles(SerializationContext c, Runfiles value, CodedOutputStream out)
      throws SerializationException, IOException {
    Runfiles.SerializationData data = runfilesData(c, value);
    validateRunfiles(c, data);
    if (value == Runfiles.EMPTY) {
      requireCanonicalEmpty(data);
    }
    out.writeBoolNoTag(value == Runfiles.EMPTY);
    c.serialize(data.prefix(), out);
    c.serialize(data.artifacts(), out);
    c.serialize(data.symlinks(), out);
    c.serialize(data.rootSymlinks(), out);
    out.writeUInt32NoTag(data.conflictPolicy().ordinal());
    c.serialize(data.cachedAllArtifacts(), out);
  }

  private Runfiles readRunfiles(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    boolean singleton = readBoolean(in);
    String prefix = NativeAnalysisObjectCodecs.read(c, in, String.class);
    var artifacts = artifactSet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    var symlinks = symlinkSet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    var rootSymlinks = symlinkSet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    var policy = enumValue(Runfiles.ConflictPolicy.values(), in.readUInt32());
    var cached = nullable(c, in, NestedSet.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(64);
    var data =
        new Runfiles.SerializationData(
            prefix,
            artifacts,
            symlinks,
            rootSymlinks,
            policy,
            cached == null ? null : artifactSet(cached));
    validateRunfiles(c, data);
    if (singleton) {
      var canonical = runfilesData(c, Runfiles.EMPTY);
      requireCanonicalEmpty(canonical);
      if (!prefix.isEmpty()
          || artifacts != canonical.artifacts()
          || symlinks != canonical.symlinks()
          || rootSymlinks != canonical.rootSymlinks()
          || policy != canonical.conflictPolicy()
          || cached != canonical.cachedAllArtifacts()) {
        throw invalid("Noncanonical empty runfiles");
      }
      return Runfiles.EMPTY;
    }
    admission(c).reserveBytes(72);
    return Runfiles.fromSerializationData(data);
  }

  private static Runfiles.SerializationData runfilesData(
      SerializationDependencyProvider c, Runfiles value) throws SerializationException {
    if (value.getClass() != Runfiles.class) {
      throw invalid("Custom runfiles value implementation is unsupported");
    }
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(64);
    try {
      return value.serializationData();
    } catch (IllegalStateException e) {
      throw new SerializationException("Runfiles custom empty-files supplier is unsupported", e);
    }
  }

  @SuppressWarnings("ReferenceEquality")
  private static void requireCanonicalEmpty(Runfiles.SerializationData data)
      throws SerializationException {
    Object empty = NestedSetBuilder.emptySet(Order.STABLE_ORDER);
    Object emptyArtifacts = NestedSetBuilder.emptySet(Order.COMPILE_ORDER);
    if (!data.prefix().isEmpty()
        || data.artifacts() != emptyArtifacts
        || data.symlinks() != empty
        || data.rootSymlinks() != empty
        || data.conflictPolicy() != Runfiles.ConflictPolicy.WARN
        || data.cachedAllArtifacts() != null) {
      throw invalid("Mutated global empty runfiles is unsupported");
    }
  }

  private void writeTree(SerializationContext c, RunfilesTreeImpl value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (value.getClass() != RunfilesTreeImpl.class) {
      throw invalid("Custom runfiles tree implementation is unsupported");
    }
    var data = treeData(c, value);
    requirePath(data.execPath());
    requireOriginatingRoot(data.originatingTargetRoot());
    if (data.repoMappingManifest() != null) {
      requireInput(data.repoMappingManifest());
    }
    c.serialize(data.execPath(), out);
    c.serialize(data.runfiles(), out);
    c.serialize(data.repoMappingManifest(), out);
    c.serialize(data.originatingTargetRoot(), out);
    out.writeBoolNoTag(data.buildRunfileLinks());
    out.writeBoolNoTag(data.cacheMapping());
    out.writeUInt32NoTag(data.runfileSymlinksMode().ordinal());
  }

  private RunfilesTreeImpl readTree(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    var path = NativeAnalysisObjectCodecs.read(c, in, PathFragment.class);
    requirePath(path);
    var runfiles = NativeAnalysisObjectCodecs.read(c, in, Runfiles.class);
    var manifest = nullable(c, in, Artifact.class);
    if (manifest != null) {
      requireInput(manifest);
    }
    var root = nullable(c, in, ArtifactRoot.class);
    requireOriginatingRoot(root);
    boolean buildLinks = readBoolean(in);
    boolean cacheMapping = readBoolean(in);
    var mode = enumValue(RunfileSymlinksMode.values(), in.readUInt32());
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(128);
    return RunfilesTreeImpl.fromSerializationData(
        new RunfilesTreeImpl.SerializationData(
            path, runfiles, manifest, root, buildLinks, cacheMapping, mode));
  }

  private void requireOriginatingRoot(@Nullable ArtifactRoot root) throws SerializationException {
    if (root != null) {
      if (root.isSourceRoot()) {
        throw invalid("Runfiles originating target root must be an output root");
      }
      requirePath(root.getExecPath());
    }
  }

  private static RunfilesTreeImpl.SerializationData treeData(
      SerializationDependencyProvider c, RunfilesTreeImpl tree) throws SerializationException {
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(64);
    return tree.serializationData();
  }

  private void writeProxy(SerializationContext c, FileContentsProxy value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(48);
    var status = value.toMetadataOnlyFileStatus(0);
    out.writeInt64NoTag(status.getLastChangeTimeNanos());
    out.writeInt64NoTag(status.getLastModifiedTimeNanos());
    out.writeInt64NoTag(status.getNodeId());
  }

  private FileContentsProxy readProxy(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    admission(c).reserveBytes(40);
    return new FileContentsProxy(in.readInt64(), in.readInt64(), in.readInt64());
  }

  private void requireMetadata(SerializationDependencyProvider c, FileArtifactValue value)
      throws SerializationException {
    if (value.getClass() == UNRESOLVED_METADATA_CLASS) {
      var expected = unresolvedMetadata(c, value.getUnresolvedSymlinkTarget());
      if (!Arrays.equals(value.getDigest(), expected.getDigest())) {
        throw invalid("Unresolved symlink digest differs from its native target");
      }
      return;
    }
    boolean resolved = value.getClass() == RESOLVED_METADATA_CLASS;
    if (value.getClass() != REGULAR_METADATA_CLASS && !resolved) {
      throw invalid("Only bounded local regular or unresolved-symlink input metadata is supported");
    }
    try {
      byte[] digest = value.getDigest();
      long size = value.getSize();
      if (digest == null || digest.length > 64 || size < 0) {
        throw invalid("Invalid local regular input metadata");
      }
      if (resolved) {
        var path = value.getResolvedPath();
        requireResolvedPath(path);
        // The native wrapper hides its delegate. Keep the known regular wrapper on the LEFT:
        // its final native delegate's equals first checks exact class, then digest/proxy/size.
        // An unknown delegate can mimic the scalars or lie in equals, so reversing this test
        // would admit remote, inline or custom implementations. Native construction flattens
        // repeated resolved wrappers, which this one resolved path faithfully represents.
        admission(c).reserveObjects(2);
        admission(c).reserveBytes(96);
        var regular = FileArtifactValue.createForNormalFile(digest, value.getContentsProxy(), size);
        if (!FileArtifactValue.createFromExistingWithResolvedPath(regular, path).equals(value)) {
          throw invalid("Resolved input delegate is not exact local regular metadata");
        }
      }
    } catch (RuntimeException unsupportedDelegate) {
      // Unknown delegates may reject scalar reads; do not format them or retain their exception.
      throw invalid("Unsupported resolved input metadata delegate");
    }
  }

  private FileArtifactValue unresolvedMetadata(SerializationDependencyProvider c, String target)
      throws SerializationException {
    if (target.length() > profile.codecPathCharacters() || target.indexOf('\0') >= 0) {
      throw invalid("Unresolved symlink target exceeds its finite path bound");
    }
    collection(admission(c), target.length(), 4, 512);
    // Normalized path validation, native hashing temporaries, digest and exact metadata wrapper.
    admission(c).reserveObjects(16);
    var path = PathFragment.create(target);
    requirePath(path);
    if (!path.getPathString().equals(target)) {
      throw invalid("Unresolved symlink target is not normalized");
    }
    return FileArtifactValue.createForUnresolvedSymlinkForSerialization(
        target, fileSystem.getDigestFunction().getHashFunction());
  }

  private void requireInputMetadata(
      SerializationDependencyProvider c, Artifact input, FileArtifactValue value)
      throws SerializationException {
    requireMetadata(c, value);
    if ((input.getClass() == UnresolvedSymlinkArtifact.class)
        != (value.getClass() == UNRESOLVED_METADATA_CLASS)) {
      throw invalid("Unresolved symlink artifact and metadata kinds differ");
    }
  }

  private void requireResolvedPath(@Nullable PathFragment path) throws SerializationException {
    if (path == null || !path.isAbsolute()) {
      throw invalid("Resolved input path must be absolute");
    }
    requirePath(path);
  }

  private void writeMetadata(SerializationContext c, FileArtifactValue value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireMetadata(c, value);
    if (value.getClass() == UNRESOLVED_METADATA_CLASS) {
      out.writeUInt32NoTag(2);
      c.serialize(value.getUnresolvedSymlinkTarget(), out);
      return;
    }
    boolean resolved = value.getClass() == RESOLVED_METADATA_CLASS;
    out.writeUInt32NoTag(resolved ? 1 : 0);
    byte[] digest = value.getDigest();
    collection(admission(c), digest.length, 1, 16);
    out.writeUInt32NoTag(digest.length);
    out.writeRawBytes(digest);
    c.serialize(value.getContentsProxy(), out);
    out.writeInt64NoTag(value.getSize());
    if (resolved) {
      c.serialize(value.getResolvedPath(), out);
    }
  }

  private FileArtifactValue readMetadata(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int kind = in.readUInt32();
    if (kind == 2) {
      return unresolvedMetadata(c, NativeAnalysisObjectCodecs.read(c, in, String.class));
    }
    if (kind != 0 && kind != 1) {
      throw invalid("Unknown runfiles input metadata kind");
    }
    boolean resolved = kind == 1;
    int size = in.readUInt32();
    if (size < 0 || size > 64) {
      throw invalid("Invalid regular input digest length");
    }
    collection(admission(c), size, 1, 16);
    byte[] digest = in.readRawBytes(size);
    var proxy = nullable(c, in, FileContentsProxy.class);
    long length = in.readInt64();
    if (length < 0) {
      throw invalid("Negative regular input size");
    }
    admission(c).reserveBytes(40);
    var regular = FileArtifactValue.createForNormalFile(digest, proxy, length);
    if (!resolved) {
      return regular;
    }
    var path = NativeAnalysisObjectCodecs.read(c, in, PathFragment.class);
    requireResolvedPath(path);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(40);
    return FileArtifactValue.createFromExistingWithResolvedPath(regular, path);
  }

  private void writeRich(SerializationContext c, RunfilesArtifactValue value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(80);
    var data = value.serializationData();
    if (!data.trees().isEmpty()
        || !data.filesets().isEmpty()
        || !data.treeValues().isEmpty()
        || !data.filesetValues().isEmpty()
        || data.runfilesTree().getClass() != RunfilesTreeImpl.class
        || data.files().size() != data.fileValues().size()) {
      throw invalid("Runfiles trees, filesets or custom implementations require a separate codec");
    }
    requireFiles(data.files());
    requireClosure(c, (RunfilesTreeImpl) data.runfilesTree(), data.files());
    c.serialize(data.runfilesTree(), out);
    c.serialize(data.files(), out);
    collection(admission(c), data.fileValues().size(), 8, 32);
    out.writeUInt32NoTag(data.fileValues().size());
    for (int i = 0; i < data.fileValues().size(); i++) {
      var metadata = data.fileValues().get(i);
      requireInputMetadata(c, data.files().get(i), metadata);
      c.serialize(metadata, out);
    }
  }

  private RunfilesArtifactValue readRich(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    var tree = NativeAnalysisObjectCodecs.read(c, in, RunfilesTreeImpl.class);
    var files =
        checkedList(NativeAnalysisObjectCodecs.read(c, in, ImmutableList.class), Artifact.class);
    requireFiles(files);
    requireClosure(c, tree, files);
    int size = count(c, in, 16, 64);
    if (size != files.size() || size > profile.codecEntries()) {
      throw invalid("Runfiles metadata/input count mismatch");
    }
    admission(c).reserveObjects(1);
    var values = ImmutableList.<FileArtifactValue>builderWithExpectedSize(size);
    for (int i = 0; i < size; i++) {
      var value = NativeAnalysisObjectCodecs.read(c, in, FileArtifactValue.class);
      requireInputMetadata(c, files.get(i), value);
      values.add(value);
    }
    // Never call getMapping/getArtifacts while admitting producer values. Decode owns its newly
    // reconstructed, bounded tree, and may now do the native mapping/digest work once.
    reserveExpansion(c, treeData(c, tree), files.size());
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(256);
    return new RunfilesArtifactValue(
        tree,
        files,
        values.build(),
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of(),
        ImmutableList.of());
  }

  private void requireFiles(ImmutableList<Artifact> files) throws SerializationException {
    if (files.size() > profile.codecEntries()) {
      throw invalid("Runfiles input count exceeds finite limit");
    }
    for (Artifact file : files) {
      requireInput(file);
    }
  }

  private void requireClosure(
      SerializationDependencyProvider c, RunfilesTreeImpl tree, ImmutableList<Artifact> files)
      throws SerializationException {
    collection(admission(c), files.size(), 64, 64);
    admission(c).reserveObjects(1 + files.size()); // HashMap plus one node per admitted input.
    Set<Artifact> inputs = new HashSet<>(0);
    try {
      for (Artifact file : files) {
        if (!inputs.add(file)) {
          throw invalid("Duplicate runfiles file input");
        }
      }
      var treeData = treeData(c, tree);
      var data = runfilesData(c, treeData.runfiles());
      var walk = new Expansion(c, data.prefix().length(), inputs);
      walk.walk(data.artifacts(), false);
      walk.walk(data.symlinks(), true);
      walk.walk(data.rootSymlinks(), true);
      if (data.cachedAllArtifacts() != null) {
        walk.walk(data.cachedAllArtifacts(), false);
      }
      if (treeData.repoMappingManifest() != null
          && !inputs.contains(treeData.repoMappingManifest())) {
        throw invalid("Runfiles repository manifest is absent from file inputs");
      }
    } finally {
      inputs.clear();
    }
  }

  private void requireInput(Artifact artifact) throws SerializationException {
    if (artifact.getClass() != SourceArtifact.class
        && artifact.getClass() != DerivedArtifact.class
        && artifact.getClass() != UnresolvedSymlinkArtifact.class) {
      throw invalid("Nonordinary runfiles input artifact requires a separate codec");
    }
    requirePath(artifact.getExecPath());
  }

  private void requirePath(PathFragment path) throws SerializationException {
    if (path.getPathString().length() > profile.codecPathCharacters()
        || path.segmentCount() > profile.codecPathSegments()) {
      throw invalid("Runfiles path exceeds finite expansion bound");
    }
  }

  @SuppressWarnings("unchecked")
  private static NestedSet<Artifact> artifactSet(NestedSet<?> value) {
    return (NestedSet<Artifact>) value;
  }

  @SuppressWarnings("unchecked")
  private static NestedSet<SymlinkEntry> symlinkSet(NestedSet<?> value) {
    return (NestedSet<SymlinkEntry>) value;
  }

  private Expansion validateRunfiles(
      SerializationDependencyProvider c, Runfiles.SerializationData data)
      throws SerializationException {
    if (data.prefix().length() > profile.codecPrefixCharacters()
        || data.prefix().contains("/")
        || data.prefix().contains("\\")
        || data.prefix().equals(".")
        || data.prefix().equals("..")) {
      throw invalid("Unsupported runfiles workspace prefix");
    }
    Set<Artifact> union = data.cachedAllArtifacts() == null ? null : newArtifactSet(c);
    Set<Artifact> cached = data.cachedAllArtifacts() == null ? null : newArtifactSet(c);
    var expansion = new Expansion(c, data.prefix().length(), null, union);
    try {
      expansion.walk(data.artifacts(), false);
      expansion.walk(data.symlinks(), true);
      expansion.walk(data.rootSymlinks(), true);
      if (data.cachedAllArtifacts() != null) {
        // Validate the cache's membership without rebuilding/normalizing its wrapper or DAG. A
        // subset cache otherwise silently drops inputs from getArtifacts while getMapping keeps
        // them. Ordering and aliases are serialized exactly, not inferred from this temporary set.
        new Expansion(c, data.prefix().length(), union, cached)
            .walk(data.cachedAllArtifacts(), false);
        if (!union.equals(cached)) {
          throw invalid("Runfiles cached artifacts differ from their structural union");
        }
      }
      return expansion;
    } finally {
      if (union != null) {
        union.clear();
        cached.clear();
      }
    }
  }

  private static Set<Artifact> newArtifactSet(SerializationDependencyProvider c)
      throws SerializationException {
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(96);
    return new HashSet<>(0);
  }

  private void reserveExpansion(
      SerializationDependencyProvider c, RunfilesTreeImpl.SerializationData tree, int files)
      throws SerializationException {
    var expansion = validateRunfiles(c, runfilesData(c, tree.runfiles()));
    if (tree.repoMappingManifest() != null) {
      requireInput(tree.repoMappingManifest());
      expansion.leaf(tree.repoMappingManifest().getExecPath());
    }
    // Native mapping adds at most a repo-mapping entry and a synthetic workspace .runfile.
    int entries = expansion.leaves + 2;
    collection(admission(c), entries, 1024, 4096);
    admission(c).reserveObjects(Math.multiplyExact(entries, 16));
    admission(c).reserveObjects(Math.toIntExact(expansion.pathObjects));
    admission(c).reserveBytes(expansion.pathWork + 4096L + 128L * files);
  }

  /** Bounded structural walk. Never flatten a nested set, resolve storage, or invoke callbacks. */
  private final class Expansion {
    private final SerializationDependencyProvider context;
    private final int prefixChars;
    @Nullable private final Set<Artifact> inputs;
    @Nullable private final Set<Artifact> observed;
    private int slots;
    private int leaves;
    private long pathWork;
    private long pathObjects;

    Expansion(SerializationDependencyProvider context, int prefixChars)
        throws SerializationException {
      this(context, prefixChars, null, null);
    }

    Expansion(
        SerializationDependencyProvider context, int prefixChars, @Nullable Set<Artifact> inputs)
        throws SerializationException {
      this(context, prefixChars, inputs, null);
    }

    Expansion(
        SerializationDependencyProvider context,
        int prefixChars,
        @Nullable Set<Artifact> inputs,
        @Nullable Set<Artifact> observed)
        throws SerializationException {
      this.context = context;
      this.prefixChars = prefixChars;
      this.inputs = inputs;
      this.observed = observed;
      admission(context).reserveObjects(1);
      admission(context).reserveBytes(40);
    }

    void walk(NestedSet<?> set, boolean symlinks) throws SerializationException {
      if (set.isFromStorage() || !set.isReady()) {
        throw invalid("Stored/future runfiles nested sets require an ownership codec");
      }
      admission(context).reserveObjects(3);
      // The explicit stack has one slot per admitted array depth. Charge its full capacity
      // before allocating it; map entries and frames are charged before each insertion.
      admission(context).reserveBytes(96L + 64 + 8L * (profile.codecNestedDepth() + 1));
      var visited = new IdentityHashMap<Object[], Frame>(0);
      var stack = new Frame[profile.codecNestedDepth() + 1];
      try {
        int count = enter(set.getChildren(), symlinks, visited, stack, 0) < 0 ? 1 : 0;
        while (count > 0) {
          Frame frame = stack[count - 1];
          if (frame.next == frame.children.length) {
            checkDepth(frame.depth + frame.height);
            frame.complete = true;
            stack[--count] = null;
            if (count > 0) {
              stack[count - 1].height = Math.max(stack[count - 1].height, frame.height + 1);
            }
            continue;
          }
          int height = enter(frame.children[frame.next++], symlinks, visited, stack, count);
          if (height < 0) {
            count++;
          } else {
            frame.height = Math.max(frame.height, height + 1);
            checkDepth(frame.depth + frame.height);
          }
        }
      } finally {
        Arrays.fill(stack, null);
        visited.clear();
      }
    }

    private static final class Frame {
      final Object[] children;
      final int depth;
      int next;
      int height;
      boolean complete;

      Frame(Object[] children, int depth) {
        this.children = children;
        this.depth = depth;
      }
    }

    private void checkDepth(int depth) throws SerializationException {
      if (depth > profile.codecNestedDepth()) {
        throw invalid("Runfiles nested DAG exceeds finite traversal bound");
      }
    }

    /** Returns a completed subtree height, or -1 after pushing a newly encountered array. */
    private int enter(
        Object node,
        boolean symlinks,
        IdentityHashMap<Object[], Frame> visited,
        Frame[] stack,
        int depth)
        throws SerializationException {
      checkDepth(depth);
      if (++slots > profile.codecEntries()) {
        throw invalid("Runfiles nested DAG exceeds finite traversal bound");
      }
      if (node instanceof Object[] children) {
        Frame prior = visited.get(children);
        if (prior != null) {
          if (!prior.complete) {
            throw invalid("Cyclic runfiles nested DAG");
          }
          // A black subtree may first have been reached by a shallower path. Its complete
          // height applies at every alias, without repeating any of its edge or path work.
          checkDepth(depth + prior.height);
          return prior.height;
        }
        if (children.length > profile.codecEntries() - slots) {
          throw invalid("Runfiles nested array exceeds finite traversal bound");
        }
        admission(context).reserveObjects(2);
        admission(context).reserveBytes(192);
        var frame = new Frame(children, depth);
        visited.put(children, frame);
        stack[depth] = frame;
        return -1;
      } else if (symlinks && node instanceof SymlinkEntry link) {
        requireLink(link.getPath(), link.getArtifact());
        requirePresent(link.getArtifact());
        leaf(link.getPath());
      } else if (!symlinks && node instanceof Artifact artifact) {
        requireInput(artifact);
        requirePresent(artifact);
        leaf(artifact.getExecPath());
      } else {
        throw invalid("Unexpected runfiles nested-set leaf type");
      }
      return 0;
    }

    private void requirePresent(Artifact artifact) throws SerializationException {
      if (inputs != null && !inputs.contains(artifact)) {
        throw invalid("Runfiles mapping artifact is absent from file inputs");
      }
      if (observed != null && !observed.contains(artifact)) {
        collection(admission(context), 1, 96, 0);
        observed.add(artifact);
      }
    }

    private void leaf(PathFragment path) throws SerializationException {
      requirePath(path);
      leaves++;
      // Bound each parent-path scan plus workspace-prefixed copies before native map expansion.
      // Include the external-repository rewrite and synthetic components conservatively.
      long chars = path.getPathString().length() + prefixChars + 32L;
      long parents = path.segmentCount() + 4L;
      pathWork += 16L * chars * parents + 512L * parents;
      pathObjects += 16L + 8L * parents;
      if (pathWork > profile.mappingWorkBytes()) {
        throw invalid("Runfiles mapping path work exceeds finite expansion bound");
      }
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void hashText(MessageDigest digest, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    digest.update((byte) (bytes.length >>> 24));
    digest.update((byte) (bytes.length >>> 16));
    digest.update((byte) (bytes.length >>> 8));
    digest.update((byte) bytes.length);
    digest.update(bytes);
  }

  private static final class LimitedOutput extends OutputStream {
    private final OutputStream delegate;
    private int remaining;

    LimitedOutput(OutputStream delegate, int maximum) {
      this.delegate = Objects.requireNonNull(delegate);
      remaining = maximum;
    }

    @Override
    public void write(int value) throws IOException {
      if (remaining == 0) {
        throw new IOException("Runfiles record exceeds byte limit");
      }
      remaining--;
      delegate.write(value);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, bytes.length);
      if (length > remaining) {
        throw new IOException("Runfiles record exceeds byte limit");
      }
      remaining -= length;
      delegate.write(bytes, offset, length);
    }
  }
}
