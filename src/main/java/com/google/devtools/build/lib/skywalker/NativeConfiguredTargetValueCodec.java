// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedNestedSet;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.collection;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.count;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.readBoolean;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.typed;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.actions.ActionAnalysisMetadata;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.FilesToRunProvider;
import com.google.devtools.build.lib.analysis.OutputGroupInfo;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesProvider;
import com.google.devtools.build.lib.analysis.SymlinkEntry;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMap;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMapBuilder;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMapImpl;
import com.google.devtools.build.lib.analysis.config.ConfigMatchingProvider;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.analysis.constraints.EnvironmentCollection;
import com.google.devtools.build.lib.analysis.constraints.SupportedEnvironments;
import com.google.devtools.build.lib.analysis.constraints.SupportedEnvironmentsProvider;
import com.google.devtools.build.lib.analysis.test.InstrumentedFilesInfo;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.PackageSpecification.PackageGroupContents;
import com.google.devtools.build.lib.packages.RuleClassId;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import net.starlark.java.eval.Tuple;

/**
 * A bounded, complete local envelope for the explicitly supported native filegroup subset.
 *
 * <p>All local providers, nullable transitive package metadata, ordinary artifacts and nested-set
 * arrays participate in one memo operation. Native actions, custom providers, configured
 * conditions, runfiles support, symlinks and callback suppliers are rejected. There is no graph
 * callback, live baseline, artifact cache or generic serialization fallback. This codec does not
 * enable a pager; mutable configured-target clearing and cross-value ownership remain separate
 * integration gates. The caller must serialize a quiescent local value and authenticate stored
 * bytes; the header binds the codec schema and runtime, not payload integrity.
 *
 * <p>Configuration representatives use the finite raw-options snapshot mode and a fresh admitted
 * identity domain per operation. Native key interners retain their normal representative selection;
 * this is not a cross-page identity guarantee or support for arbitrary option container classes.
 */
public final class NativeConfiguredTargetValueCodec {
  private static final byte[] MAGIC = {'S', 'W', 'C', 'T', 3};
  private static final int HEADER_BYTES = MAGIC.length + 32;
  private static final String FORMAT = "strict-native-filegroup-envelope-v3";
  private static final int MAX_PROVIDERS = 6;
  private static final int MAX_GROUPS = 4096;
  private static final SupportedEnvironments EMPTY_SUPPORTED_ENVIRONMENTS = emptyEnvironments();
  private final FileSystem fileSystem;
  private final SerializationLimits limits;
  private final int maximumRecordBytes;
  private final ObjectCodecRegistry registry;
  private final byte[] identity;

  public NativeConfiguredTargetValueCodec(
      FileSystem fileSystem,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      SerializationLimits limits,
      int maximumRecordBytes) {
    this.fileSystem = Objects.requireNonNull(fileSystem);
    this.limits = Objects.requireNonNull(limits);
    if (maximumRecordBytes < 256 || maximumRecordBytes > (64 << 20)) {
      throw new IllegalArgumentException("Invalid local configured-target record limit");
    }
    this.maximumRecordBytes = maximumRecordBytes;
    NativeBuildOptionsCodec options =
        NativeBuildOptionsCodec.forSnapshots(optionClasses, runtimeIdentity);
    var builder =
        ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).computeChecksum(true);
    NativeAnalysisObjectCodecs.addTo(builder, options);
    // Native provider factories reuse these immutable empty sets. Keep their aliases canonical.
    for (Order order : Order.values()) {
      builder.addReferenceConstant(NestedSetBuilder.emptySet(order));
    }
    builder.addReferenceConstant(FileProvider.EMPTY);
    builder.addReferenceConstant(FilesToRunProvider.EMPTY);
    builder.addReferenceConstant(InstrumentedFilesInfo.EMPTY);
    // Native constraint checking contributes this exact observation even to ordinary filegroups.
    // Its canonical instance certifies empty static/refined sets AND no removed culprits.
    builder.addReferenceConstant(EMPTY_SUPPORTED_ENVIRONMENTS);
    addProviderCodecs(builder);
    builder.add(
        typed(
            RuleClassId.class,
            (c, value, out) -> {
              requireFilegroup(value);
              c.serialize(value.name(), out);
              c.serialize(value.key(), out);
            },
            (c, in) -> {
              admission(c).reserveBytes(32);
              RuleClassId value =
                  new RuleClassId(
                      NativeAnalysisObjectCodecs.read(c, in, String.class),
                      NativeAnalysisObjectCodecs.read(c, in, String.class));
              requireFilegroup(value);
              return value;
            }));
    builder.add(typed(RuleConfiguredTarget.class, this::writeTarget, this::readTarget));
    builder.add(typed(RuleConfiguredTargetValue.class, this::writeValue, this::readValue));
    registry = builder.build();
    MessageDigest digest = sha256();
    hashText(digest, FORMAT);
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

  /** Writes to caller-owned bounded storage; an exception means the partial record is unusable. */
  public void write(RuleConfiguredTargetValue value, OutputStream destination)
      throws SerializationException, IOException {
    Objects.requireNonNull(value);
    var output = new LimitedOutput(destination, maximumRecordBytes);
    output.write(MAGIC);
    output.write(identity);
    var operation = NativeAnalysisObjectCodecs.operation(registry, fileSystem, limits, true);
    operation.serializeMemoizedToStream(value, output, 256);
  }

  /** Rejects the schema before allocating a body copy or invoking any value codec. */
  public RuleConfiguredTargetValue read(byte[] record) throws SerializationException {
    if (record == null || record.length < HEADER_BYTES || record.length > maximumRecordBytes) {
      throw invalid("Configured-target record length is outside its bound");
    }
    for (int i = 0; i < MAGIC.length; i++) {
      if (record[i] != MAGIC[i]) {
        throw invalid("Unknown configured-target record format");
      }
    }
    for (int i = 0; i < identity.length; i++) {
      if (record[MAGIC.length + i] != identity[i]) {
        throw invalid("Configured-target schema/runtime identity differs");
      }
    }
    var operation = NativeAnalysisObjectCodecs.operation(registry, fileSystem, limits, true);
    byte[] body = operation.copyInput(record, HEADER_BYTES);
    Object value = operation.deserializeMemoized(body);
    if (!(value instanceof RuleConfiguredTargetValue target)) {
      throw invalid("Configured-target envelope has the wrong root value");
    }
    return target;
  }

  @SuppressWarnings(
      "ReferenceEquality") // The outer value must retain its target's exact action list.
  private void writeValue(
      SerializationContext c, RuleConfiguredTargetValue value, CodedOutputStream out)
      throws SerializationException, IOException {
    RuleConfiguredTarget target = value.getConfiguredTarget();
    if (target == null || value.getActions() != target.getActions()) {
      throw invalid("Cleared or inconsistent configured-target value is unsupported");
    }
    c.serialize(target, out);
    NestedSet<Package.Metadata> packages = value.getTransitivePackages();
    c.serialize(packages, out);
    if (packages != null) {
      checkedNestedSet(c, packages, Package.Metadata.class);
    }
  }

  private RuleConfiguredTargetValue readValue(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    RuleConfiguredTarget target =
        NativeAnalysisObjectCodecs.read(c, in, RuleConfiguredTarget.class);
    NestedSet<?> packages = nullable(c, in, NestedSet.class);
    admission(c).reserveBytes(40);
    return new RuleConfiguredTargetValue(
        target, packages == null ? null : checkedNestedSet(c, packages, Package.Metadata.class));
  }

  private void writeTarget(
      SerializationContext c, RuleConfiguredTarget value, CodedOutputStream out)
      throws SerializationException, IOException {
    requireFilegroup(value.getRuleClassId());
    if (!value.getActions().isEmpty()
        || !value.getConfigConditions().isEmpty()
        || !(value.getLookupKey() instanceof ConfiguredTargetKey)) {
      throw invalid("Only action-free native filegroups without conditions are supported");
    }
    c.serialize(value.getLookupKey(), out);
    writeSet(c, value.getVisibility(), PackageGroupContents.class, out);
    c.serialize(value.getProvidersForSerialization(), out);
    c.serialize(value.getConfigConditions(), out);
    c.serialize(value.getImplicitDeps(), out);
    c.serialize(value.getRuleClassId(), out);
    c.serialize(value.getActions(), out);
  }

  private RuleConfiguredTarget readTarget(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    ConfiguredTargetKey key = NativeAnalysisObjectCodecs.read(c, in, ConfiguredTargetKey.class);
    NestedSet<PackageGroupContents> visibility = readSet(c, in, PackageGroupContents.class);
    TransitiveInfoProviderMap providers =
        NativeAnalysisObjectCodecs.read(c, in, TransitiveInfoProviderMapImpl.class);
    ImmutableMap<?, ?> conditions = NativeAnalysisObjectCodecs.read(c, in, ImmutableMap.class);
    ImmutableList<ConfiguredTargetKey> implicit =
        checkedList(
            NativeAnalysisObjectCodecs.read(c, in, ImmutableList.class), ConfiguredTargetKey.class);
    RuleClassId ruleClass = NativeAnalysisObjectCodecs.read(c, in, RuleClassId.class);
    ImmutableList<?> actions = NativeAnalysisObjectCodecs.read(c, in, ImmutableList.class);
    if (!conditions.isEmpty() || !actions.isEmpty()) {
      throw invalid("Unsupported filegroup action or configuration condition");
    }
    admission(c).reserveBytes(80);
    return RuleConfiguredTarget.fromSerialization(
        key,
        visibility,
        providers,
        emptyConditions(conditions),
        implicit,
        ruleClass,
        emptyActions(actions));
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<Label, ConfigMatchingProvider> emptyConditions(
      ImmutableMap<?, ?> map) {
    return (ImmutableMap<Label, ConfigMatchingProvider>) map;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableList<ActionAnalysisMetadata> emptyActions(ImmutableList<?> list) {
    return (ImmutableList<ActionAnalysisMetadata>) list;
  }

  private static void requireFilegroup(RuleClassId id) throws SerializationException {
    if (!id.name().equals("filegroup") || !id.key().equals("filegroup")) {
      throw invalid("Unsupported configured-target rule class");
    }
  }

  private void addProviderCodecs(ObjectCodecRegistry.Builder builder) {
    builder.add(
        typed(TransitiveInfoProviderMapImpl.class, this::writeProviders, this::readProviders));
    builder.add(
        typed(
            FileProvider.class,
            (c, value, out) -> writeSet(c, value.getFilesToBuild(), Artifact.class, out),
            (c, in) -> {
              NestedSet<Artifact> files = readSet(c, in, Artifact.class);
              if (files.isEmpty()) {
                throw invalid("Empty file provider requires its native constant");
              }
              admission(c).reserveBytes(24);
              return FileProvider.of(files);
            }));
    builder.add(
        typed(
            FilesToRunProvider.class,
            (c, value, out) -> {
              if (value.getRunfilesSupport() != null) {
                throw invalid("Runfiles support is unsupported");
              }
              writeSet(c, value.getFilesToRun(), Artifact.class, out);
              c.serialize(value.getExecutable(), out);
            },
            (c, in) -> {
              NestedSet<Artifact> files = readSet(c, in, Artifact.class);
              if (files.isEmpty()) {
                throw invalid("Empty files-to-run provider requires its native constant");
              }
              admission(c).reserveBytes(40);
              return FilesToRunProvider.create(files, null, nullable(c, in, Artifact.class));
            }));
    builder.add(typed(Runfiles.class, this::writeRunfiles, this::readRunfiles));
    builder.add(
        typed(
            RunfilesProvider.class,
            (c, value, out) -> {
              c.serialize(value.getDefaultRunfiles(), out);
              c.serialize(value.getDataRunfiles(), out);
            },
            (c, in) -> {
              admission(c).reserveBytes(32);
              return RunfilesProvider.withData(
                  NativeAnalysisObjectCodecs.read(c, in, Runfiles.class),
                  NativeAnalysisObjectCodecs.read(c, in, Runfiles.class));
            }));
    builder.add(
        typed(InstrumentedFilesInfo.class, this::writeInstrumentation, this::readInstrumentation));
    builder.add(typed(OutputGroupInfo.class, this::writeOutputGroups, this::readOutputGroups));
  }

  private void writeProviders(
      SerializationContext c, TransitiveInfoProviderMapImpl value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (value.getClass() != TransitiveInfoProviderMapImpl.class) {
      throw invalid("Unsupported configured-target provider map implementation");
    }
    int size = value.getProviderCount();
    if (size > MAX_PROVIDERS) {
      throw invalid("Unsupported configured-target providers");
    }
    collection(admission(c), size, 32, 64);
    out.writeUInt32NoTag(size);
    int seen = 0;
    for (int i = 0; i < size; i++) {
      int kind = providerKind(value.getProviderKeyAt(i), value.getProviderInstanceAt(i));
      if ((seen & (1 << kind)) != 0) {
        throw invalid("Duplicate native provider");
      }
      seen |= 1 << kind;
      out.writeUInt32NoTag(kind);
      c.serialize(value.getProviderInstanceAt(i), out);
    }
    requireBaseProviders(seen);
  }

  private TransitiveInfoProviderMapImpl readProviders(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int size = in.readUInt32();
    if (size < 0 || size > MAX_PROVIDERS) {
      throw invalid("Unsupported provider count");
    }
    collection(admission(c), size, 160, 128);
    admission(c).reserveObjects(size + 5);
    var builder = new TransitiveInfoProviderMapBuilder();
    int seen = 0;
    for (int i = 0; i < size; i++) {
      int kind = in.readUInt32();
      if (kind < 0 || kind >= MAX_PROVIDERS || (seen & (1 << kind)) != 0) {
        throw invalid("Unknown or duplicate provider kind");
      }
      seen |= 1 << kind;
      switch (kind) {
        case 0 ->
            builder.put(
                FileProvider.class, NativeAnalysisObjectCodecs.read(c, in, FileProvider.class));
        case 1 ->
            builder.put(
                FilesToRunProvider.class,
                NativeAnalysisObjectCodecs.read(c, in, FilesToRunProvider.class));
        case 2 ->
            builder.put(
                RunfilesProvider.class,
                NativeAnalysisObjectCodecs.read(c, in, RunfilesProvider.class));
        case 3 -> builder.put(NativeAnalysisObjectCodecs.read(c, in, InstrumentedFilesInfo.class));
        case 4 -> builder.put(NativeAnalysisObjectCodecs.read(c, in, OutputGroupInfo.class));
        case 5 -> builder.put(SupportedEnvironmentsProvider.class, readEmptyEnvironments(c, in));
        default -> throw new AssertionError(kind);
      }
    }
    requireBaseProviders(seen);
    return (TransitiveInfoProviderMapImpl) builder.build();
  }

  private static void requireBaseProviders(int seen) throws SerializationException {
    if ((seen & 7) != 7) {
      throw invalid("Native filegroup base providers are missing");
    }
  }

  private static int providerKind(Object key, Object value) throws SerializationException {
    if (key == FileProvider.class && value instanceof FileProvider) {
      return 0;
    }
    if (key == FilesToRunProvider.class && value instanceof FilesToRunProvider) {
      return 1;
    }
    if (key == RunfilesProvider.class && value instanceof RunfilesProvider) {
      return 2;
    }
    if (key.equals(InstrumentedFilesInfo.STARLARK_CONSTRUCTOR.getKey())
        && value instanceof InstrumentedFilesInfo) {
      return 3;
    }
    if (key.equals(OutputGroupInfo.STARLARK_CONSTRUCTOR.getKey())
        && value instanceof OutputGroupInfo) {
      return 4;
    }
    if (key == SupportedEnvironmentsProvider.class && value == EMPTY_SUPPORTED_ENVIRONMENTS) {
      return 5;
    }
    throw invalid("Unknown configured-target provider key/value");
  }

  private static SupportedEnvironments emptyEnvironments() {
    EnvironmentCollection empty = new EnvironmentCollection.Builder().build();
    return SupportedEnvironments.create(empty, empty, ImmutableMap.of());
  }

  @SuppressWarnings(
      "ReferenceEquality") // Only the complete native canonical empty observation is supported.
  private static SupportedEnvironments readEmptyEnvironments(
      DeserializationContext c, CodedInputStream in) throws SerializationException, IOException {
    SupportedEnvironments value =
        NativeAnalysisObjectCodecs.read(c, in, SupportedEnvironments.class);
    if (value != EMPTY_SUPPORTED_ENVIRONMENTS) {
      throw invalid("Nonempty supported environments require a separate codec");
    }
    return value;
  }

  private void writeRunfiles(SerializationContext c, Runfiles value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(64);
    Runfiles.SerializationData data = value.serializationData();
    if (!data.symlinks().isEmpty() || !data.rootSymlinks().isEmpty()) {
      throw invalid("Runfiles symlink entries require a separate codec");
    }
    boolean singleton = value == Runfiles.EMPTY;
    if (singleton) {
      requireCanonicalEmptyRunfiles(data);
    }
    out.writeBoolNoTag(singleton);
    c.serialize(data.prefix(), out);
    writeSet(c, data.artifacts(), Artifact.class, out);
    c.serialize(data.symlinks(), out);
    c.serialize(data.rootSymlinks(), out);
    out.writeUInt32NoTag(data.conflictPolicy().ordinal());
    c.serialize(data.cachedAllArtifacts(), out);
    if (data.cachedAllArtifacts() != null) {
      checkedNestedSet(c, data.cachedAllArtifacts(), Artifact.class);
    }
  }

  private Runfiles readRunfiles(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    boolean singleton = readBoolean(in);
    String prefix = NativeAnalysisObjectCodecs.read(c, in, String.class);
    NestedSet<Artifact> artifacts = readSet(c, in, Artifact.class);
    NestedSet<SymlinkEntry> symlinks =
        emptySet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    NestedSet<SymlinkEntry> rootSymlinks =
        emptySet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    int policy = in.readUInt32();
    Runfiles.ConflictPolicy conflict =
        switch (policy) {
          case 0 -> Runfiles.ConflictPolicy.WARN;
          case 1 -> Runfiles.ConflictPolicy.ERROR;
          default -> throw invalid("Unknown runfiles conflict policy");
        };
    NestedSet<?> cached = nullable(c, in, NestedSet.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(64);
    var data =
        new Runfiles.SerializationData(
            prefix,
            artifacts,
            symlinks,
            rootSymlinks,
            conflict,
            cached == null ? null : checkedNestedSet(c, cached, Artifact.class));
    if (singleton) {
      requireCanonicalEmptyRunfiles(data);
      admission(c).reserveObjects(1);
      admission(c).reserveBytes(64);
      requireCanonicalEmptyRunfiles(Runfiles.EMPTY.serializationData());
      return Runfiles.EMPTY;
    }
    admission(c).reserveBytes(72);
    return Runfiles.fromSerializationData(data);
  }

  @SuppressWarnings("ReferenceEquality") // A native constant cannot replace distinct memo fields.
  private static void requireCanonicalEmptyRunfiles(Runfiles.SerializationData data)
      throws SerializationException {
    if (!data.prefix().isEmpty()
        || data.artifacts() != Runfiles.EMPTY.getArtifacts()
        || data.symlinks() != Runfiles.EMPTY.getSymlinks()
        || data.rootSymlinks() != Runfiles.EMPTY.getRootSymlinks()
        || data.conflictPolicy() != Runfiles.ConflictPolicy.WARN
        || data.cachedAllArtifacts() != null) {
      throw invalid("Mutated global empty runfiles is unsupported");
    }
  }

  private void writeInstrumentation(
      SerializationContext c, InstrumentedFilesInfo value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (!value.getReportedToActualSources().isEmpty()) {
      throw invalid("Reported-source tuple mappings require a separate codec");
    }
    writeSet(c, value.getInstrumentedFiles(), Artifact.class, out);
    writeSet(c, value.getInstrumentationMetadataFiles(), Artifact.class, out);
    writeSet(c, value.getBaselineCoverageArtifacts(), Artifact.class, out);
    writeSet(c, value.getCoverageSupportFiles(), Artifact.class, out);
    requireStringMap(value.getCoverageEnvironment());
    c.serialize(value.getCoverageEnvironment(), out);
    c.serialize(value.getReportedToActualSources(), out);
  }

  private InstrumentedFilesInfo readInstrumentation(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    NestedSet<Artifact> files = readSet(c, in, Artifact.class);
    NestedSet<Artifact> metadata = readSet(c, in, Artifact.class);
    NestedSet<Artifact> baseline = readSet(c, in, Artifact.class);
    NestedSet<Artifact> support = readSet(c, in, Artifact.class);
    ImmutableMap<String, String> environment =
        requireStringMap(NativeAnalysisObjectCodecs.read(c, in, ImmutableMap.class));
    NestedSet<Tuple> reported = emptySet(NativeAnalysisObjectCodecs.read(c, in, NestedSet.class));
    admission(c).reserveBytes(72);
    return InstrumentedFilesInfo.fromSerialization(
        files, metadata, baseline, support, environment, reported);
  }

  private void writeOutputGroups(
      SerializationContext c, OutputGroupInfo value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(2); // Two bounded native iterators; never materialize field names.
    int size = 0;
    for (String ignored : value) {
      if (++size > MAX_GROUPS) {
        throw invalid("Too many output groups");
      }
    }
    collection(admission(c), size, 16, 32);
    out.writeUInt32NoTag(size);
    for (String name : value) {
      c.serialize(name, out);
      writeSet(c, value.getOutputGroup(name), Artifact.class, out);
    }
  }

  @SuppressWarnings(
      "ReferenceEquality") // Native optimization must preserve decoded nested-set aliases.
  private OutputGroupInfo readOutputGroups(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int size = count(c, in, 96, 128);
    if (size > MAX_GROUPS) {
      throw invalid("Too many output groups");
    }
    admission(c).reserveObjects(size + 4);
    var groups = ImmutableMap.<String, NestedSet<Artifact>>builderWithExpectedSize(size);
    for (int i = 0; i < size; i++) {
      groups.put(
          NativeAnalysisObjectCodecs.read(c, in, String.class), readSet(c, in, Artifact.class));
    }
    ImmutableMap<String, NestedSet<Artifact>> decoded = groups.buildOrThrow();
    OutputGroupInfo result = OutputGroupInfo.fromSerialization(decoded);
    admission(c).reserveObjects(2);
    var names = result.iterator();
    for (var entry : decoded.entrySet()) {
      if (!names.hasNext()
          || !names.next().equals(entry.getKey())
          || result.getOutputGroup(entry.getKey()) != entry.getValue()) {
        throw invalid("Noncanonical output-group representation changes memo identity or order");
      }
    }
    if (names.hasNext()) {
      throw invalid("Unexpected native output group");
    }
    return result;
  }

  private static <T> void writeSet(
      SerializationContext c, NestedSet<T> value, Class<T> type, CodedOutputStream out)
      throws SerializationException, IOException {
    c.serialize(value, out);
    checkedNestedSet(c, value, type);
  }

  private static <T> NestedSet<T> readSet(
      DeserializationContext c, CodedInputStream in, Class<T> type)
      throws SerializationException, IOException {
    return checkedNestedSet(c, NativeAnalysisObjectCodecs.read(c, in, NestedSet.class), type);
  }

  @SuppressWarnings("unchecked")
  private static <T> NestedSet<T> emptySet(NestedSet<?> value) throws SerializationException {
    if (!value.isEmpty()) {
      throw invalid("Unsupported nonempty auxiliary nested set");
    }
    return (NestedSet<T>) value;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<String, String> requireStringMap(ImmutableMap<?, ?> value)
      throws SerializationException {
    for (var entry : value.entrySet()) {
      if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
        throw invalid("Non-string coverage environment entry");
      }
    }
    return (ImmutableMap<String, String>) value;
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
        throw new IOException("Configured-target record exceeds byte limit");
      }
      remaining--;
      delegate.write(value);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, data.length);
      if (length > remaining) {
        throw new IOException("Configured-target record exceeds byte limit");
      }
      remaining -= length;
      delegate.write(data, offset, length);
    }
  }
}
