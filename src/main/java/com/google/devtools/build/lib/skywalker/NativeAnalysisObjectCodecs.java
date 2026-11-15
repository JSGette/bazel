// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentFactory.FragmentKey;
import com.google.devtools.build.lib.analysis.config.Scope;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue.CustomExecScopeValue;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.LabelValidator;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.PackageSpecification.PackageGroupContents;
import com.google.devtools.build.lib.packages.TestSize;
import com.google.devtools.build.lib.packages.TestTimeout;
import com.google.devtools.build.lib.packages.Type;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Optional;
import javax.annotation.Nullable;
import net.starlark.java.eval.StarlarkInt;

/**
 * Explicit local codecs for the immutable object DAG inside a supported analysis value.
 *
 * <p>The caller supplies a bounded memo context and a finite, runtime-bound options schema. There
 * is no class-name loading, default codec, graph lookup, artifact factory, or cross-value cache.
 * Arrays and nested sets use the same memo table as artifacts and package metadata. No nested-set
 * builder or flattening operation participates in reconstruction. Native label/key/root factories
 * retain their usual canonicalization semantics. In particular, a warm BuildConfigurationKey
 * interner may choose an equal existing BuildOptions representative; identity guarantees here cover
 * artifact occurrences and nested-set wrappers/backing arrays.
 *
 * <p>Only the structure and declared allocation requests of these codecs are admitted here. Native
 * interners and implementation overhead require separate accounting before enabling a value pager.
 */
final class NativeAnalysisObjectCodecs {
  static final String FORMAT = "strict-native-analysis-objects-v6";
  private static final int MAX_TEXT_BYTES = 65536;
  private static final int MAX_COLLECTION = 65536;
  private static final int MAX_DAG_DEPTH = 256;
  private static final Order[] ORDERS = Order.values();
  private static final TestTimeout[] TEST_TIMEOUT_VALUES = TestTimeout.values();
  private static final TestSize[] TEST_SIZE_VALUES = TestSize.values();
  private static final ArtifactRoot.RootType[] ROOT_TYPES = ArtifactRoot.RootType.values();
  private static final Package.ConfigSettingVisibilityPolicy[] VISIBILITY_POLICIES =
      Package.ConfigSettingVisibilityPolicy.values();
  private static final Object EMPTY_CHILDREN =
      NestedSetBuilder.emptySet(Order.STABLE_ORDER).getChildren();
  private static final int ARTIFACT_LEAF = 1;
  private static final int METADATA_LEAF = 2;
  private static final int VISIBILITY_LEAF = 4;
  private static final int LABEL_LEAF = 8;
  private static final int STRING_LEAF = 16;
  private static final int OTHER_LEAF = 32;

  private NativeAnalysisObjectCodecs() {}

  static Operation create(
      FileSystem fileSystem, NativeBuildOptionsCodec options, SerializationLimits limits)
      throws SerializationException {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    addTo(registry, options);
    return operation(registry.build(), fileSystem, limits, options.supportsSnapshotValues());
  }

  /** The local validation tables cannot outlive or be reused beyond this one admitted operation. */
  static Operation operation(
      ObjectCodecRegistry registry, FileSystem fileSystem, SerializationLimits limits)
      throws SerializationException {
    return operation(registry, fileSystem, limits, false);
  }

  static Operation operation(
      ObjectCodecRegistry registry,
      FileSystem fileSystem,
      SerializationLimits limits,
      boolean snapshotValues)
      throws SerializationException {
    return operation(
        registry, fileSystem, limits, snapshotValues, ImmutableClassToInstanceMap.of());
  }

  /** Dependencies are borrowed for this one operation, never installed in the codec registry. */
  static Operation operation(
      ObjectCodecRegistry registry,
      FileSystem fileSystem,
      SerializationLimits limits,
      boolean snapshotValues,
      ImmutableClassToInstanceMap<Object> extraDependencies)
      throws SerializationException {
    Admission admission = limits.newAdmission();
    admission.reserveObjects(2);
    admission.reserveBytes(96);
    if (!extraDependencies.isEmpty()) {
      admission.reserveCollection(extraDependencies.size(), 32, 64);
    }
    DagState state = new DagState(admission, Math.min(MAX_DAG_DEPTH, limits.maxDepth()));
    RawOptionValueState rawValues = null;
    var dependencies =
        ImmutableClassToInstanceMap.builder()
            .putAll(extraDependencies)
            .put(FileSystem.class, fileSystem)
            .put(DagState.class, state);
    if (snapshotValues) {
      admission.reserveObjects(1);
      admission.reserveBytes(32);
      rawValues = new RawOptionValueState(admission);
      dependencies.put(RawOptionValueState.class, rawValues);
    }
    return new Operation(
        new ObjectCodecs(registry, dependencies.build()), admission, state, rawValues);
  }

  static final class Operation {
    private final ObjectCodecs codecs;
    private final Admission admission;
    private final DagState state;
    @Nullable private final RawOptionValueState rawValues;
    private boolean started;

    private Operation(
        ObjectCodecs codecs,
        Admission admission,
        DagState state,
        @Nullable RawOptionValueState rawValues) {
      this.codecs = codecs;
      this.admission = admission;
      this.state = state;
      this.rawValues = rawValues;
    }

    void serializeMemoizedToStream(Object value, OutputStream out, int bufferSize)
        throws SerializationException {
      begin();
      try {
        codecs.serializeMemoizedToStream(value, out, bufferSize, admission);
      } finally {
        state.clear();
        if (rawValues != null) {
          rawValues.clear();
        }
      }
    }

    Object deserializeMemoized(byte[] bytes) throws SerializationException {
      begin();
      try {
        return codecs.deserializeMemoized(bytes, admission);
      } finally {
        state.clear();
        if (rawValues != null) {
          rawValues.clear();
        }
      }
    }

    private synchronized void begin() throws SerializationException {
      if (started) {
        throw invalid("Analysis operation was already used");
      }
      started = true;
    }

    SerializationLimits.Snapshot snapshot() {
      return admission.snapshot();
    }

    DagSnapshot dagSnapshot() {
      return state.snapshot();
    }

    int retainedRawOptionValues() {
      return rawValues == null ? 0 : rawValues.size();
    }

    /** Charges the bounded extra body copy used by an envelope after validating its header. */
    synchronized byte[] copyInput(byte[] record, int offset) throws SerializationException {
      if (started || offset < 0 || offset > record.length) {
        throw invalid("Invalid or already started analysis input slice");
      }
      int length = record.length - offset;
      admission.reserveObjects(1);
      admission.reserveBytes(16L + length);
      return Arrays.copyOfRange(record, offset, record.length);
    }
  }

  record DagSnapshot(int arrays, long elements, long typedChecks) {}

  /** Actual DAG depth, independent of decode call depth and untrusted NestedSet metadata. */
  private static final class DagState {
    private final Admission admission;
    private final int maximumDepth;
    private int arrays;
    private long elements;
    private long typedChecks;
    @Nullable private IdentityHashMap<Object[], Shape> shapes;

    private record Shape(int depth, boolean canonical, int leafKinds) {}

    DagState(Admission admission, int maximumDepth) {
      this.admission = admission;
      this.maximumDepth = maximumDepth;
    }

    void clear() {
      shapes = null;
    }

    DagSnapshot snapshot() {
      return new DagSnapshot(arrays, elements, typedChecks);
    }

    void record(Object[] array) throws SerializationException {
      if (shapes != null && shapes.containsKey(array)) {
        return;
      }
      int depth = array.length == 0 ? 0 : 2;
      boolean canonical = array.length >= 2;
      int leafKinds = 0;
      elements += array.length;
      for (Object child : array) {
        if (child instanceof Object[] nested) {
          Shape shape = shapes == null ? null : shapes.get(nested);
          if (nested == EMPTY_CHILDREN) {
            canonical = false;
          } else if (shape == null) {
            throw invalid("Unvalidated or cyclic analysis DAG branch");
          } else {
            depth = Math.max(depth, shape.depth() + 1);
            canonical &= shape.canonical();
            leafKinds |= shape.leafKinds();
          }
        } else {
          leafKinds |= leafKind(child);
        }
      }
      if (depth > maximumDepth) {
        throw invalid("Actual analysis DAG depth exceeds limit");
      }
      // Counts the metadata value, map entry and conservative cumulative table growth before put.
      admission.reserveObjects(2);
      admission.reserveBytes(160);
      if (shapes == null) {
        admission.reserveObjects(2);
        admission.reserveBytes(128);
        shapes = new IdentityHashMap<>(0);
      }
      shapes.put(array, new Shape(depth, canonical, leafKinds));
      arrays++;
    }

    void validate(Object children, int declaredDepth) throws SerializationException {
      if (declaredDepth > maximumDepth) {
        throw invalid("Nested-set depth exceeds operation limit");
      }
      if (!(children instanceof Object[] array) || children == EMPTY_CHILDREN) {
        return;
      }
      Shape shape = shapes == null ? null : shapes.get(array);
      if (shape == null || !shape.canonical() || declaredDepth < shape.depth()) {
        throw invalid("Noncanonical nested-set DAG or understated depth");
      }
    }

    void validateElements(Object children, int allowed) throws SerializationException {
      typedChecks++;
      int actual;
      if (children == EMPTY_CHILDREN) {
        return;
      }
      if (children instanceof Object[] array) {
        Shape shape = shapes == null ? null : shapes.get(array);
        if (shape == null) {
          throw invalid("Missing typed analysis DAG metadata");
        }
        actual = shape.leafKinds();
      } else {
        actual = leafKind(children);
      }
      if ((actual & ~allowed) != 0) {
        throw invalid("Unexpected native nested-set leaf type");
      }
    }
  }

  private static int leafKind(Object value) {
    if (value instanceof Artifact) {
      return ARTIFACT_LEAF;
    }
    if (value instanceof Package.Metadata) {
      return METADATA_LEAF;
    }
    if (value instanceof PackageGroupContents) {
      return VISIBILITY_LEAF;
    }
    if (value instanceof Label) {
      return LABEL_LEAF;
    }
    if (value instanceof String) {
      return STRING_LEAF;
    }
    return OTHER_LEAF;
  }

  /**
   * Validates a typed field using metadata computed once for each backing array, without
   * flattening.
   */
  @SuppressWarnings("unchecked")
  static <T> NestedSet<T> checkedNestedSet(
      SerializationDependencyProvider c, NestedSet<?> set, Class<T> type)
      throws SerializationException {
    if (set.isFromStorage() || !set.isReady()) {
      throw invalid("Stored/future typed nested set is unsupported");
    }
    int allowed;
    if (type == Artifact.class) {
      allowed = ARTIFACT_LEAF;
    } else if (type == Package.Metadata.class) {
      allowed = METADATA_LEAF;
    } else if (type == PackageGroupContents.class) {
      allowed = VISIBILITY_LEAF;
    } else if (type == Label.class) {
      allowed = LABEL_LEAF;
    } else if (type == String.class) {
      allowed = STRING_LEAF;
    } else {
      throw invalid("Unsupported native nested-set field type");
    }
    DagState state = dagState(c);
    Object children = set.getChildren();
    validateNestedSet(set.getApproxDepth(), children, set.getOwner(), set.getIndex());
    state.validate(children, set.getApproxDepth());
    state.validateElements(children, allowed);
    return (NestedSet<T>) set;
  }

  private static DagState dagState(SerializationDependencyProvider c)
      throws SerializationException {
    DagState state = c.getDependency(DagState.class);
    if (state == null || state.admission != admission(c)) {
      throw invalid("Analysis DAG state does not belong to this operation");
    }
    return state;
  }

  /** Adds only the audited finite set; the enclosing value codec can add its typed providers. */
  static void addTo(ObjectCodecRegistry.Builder registry, NativeBuildOptionsCodec options) {
    registry.addReferenceConstant(ArtifactOwner.NULL_OWNER);
    registry.addReferenceConstant(EMPTY_CHILDREN);
    options.registerWith(registry);
    registry.add(
        typed(
            String.class,
            NativeAnalysisObjectCodecs::writeString,
            NativeAnalysisObjectCodecs::readString));
    registry.add(
        typed(
            Object[].class,
            NativeAnalysisObjectCodecs::writeArray,
            NativeAnalysisObjectCodecs::readArray));
    registry.add(
        typed(
            NestedSet.class,
            NativeAnalysisObjectCodecs::writeNestedSet,
            NativeAnalysisObjectCodecs::readNestedSet));
    registry.add(
        typed(
            ImmutableList.class,
            NativeAnalysisObjectCodecs::writeList,
            NativeAnalysisObjectCodecs::readList));
    registry.add(
        typed(
            ImmutableSet.class,
            NativeAnalysisObjectCodecs::writeSet,
            NativeAnalysisObjectCodecs::readSet));
    registry.add(
        typed(
            ImmutableMap.class,
            (c, value, out) -> writeMap(c, value, out, options),
            (c, in) -> readMap(c, in, options)));
    registry.add(
        typed(
            TestTimeout.class,
            (c, value, out) -> out.writeUInt32NoTag(value.ordinal()),
            (c, in) -> enumValue(in, TEST_TIMEOUT_VALUES)));
    registry.add(
        typed(
            TestSize.class,
            (c, value, out) -> out.writeUInt32NoTag(value.ordinal()),
            (c, in) -> enumValue(in, TEST_SIZE_VALUES)));
    registry.add(
        typed(
            Duration.class,
            (c, value, out) -> {
              out.writeInt64NoTag(value.getSeconds());
              out.writeUInt32NoTag(value.getNano());
            },
            (c, in) -> {
              long seconds = in.readInt64();
              int nanos = in.readUInt32();
              if (nanos < 0 || nanos > 999999999) {
                throw invalid("Noncanonical native duration nanoseconds");
              }
              admission(c).reserveBytes(24);
              return Duration.ofSeconds(seconds, nanos);
            }));
    registry.add(
        typed(
            Double.class,
            (c, value, out) -> out.writeFixed64NoTag(Double.doubleToRawLongBits(value)),
            (c, in) -> {
              admission(c).reserveBytes(24);
              return Double.longBitsToDouble(in.readFixed64());
            }));
    registry.add(
        typed(
            RepositoryName.class,
            (c, value, out) -> {
              c.serialize(value.getName(), out);
              c.serialize(value.getContextRepoIfNotVisible(), out);
              c.serialize(value.getDidYouMeanSuffix(), out);
            },
            (c, in) -> {
              String name = read(c, in, String.class);
              RepositoryName context = nullable(c, in, RepositoryName.class);
              String suffix = nullable(c, in, String.class);
              if ((context == null) != (suffix == null)
                  || (context != null && !context.isVisible())) {
                throw invalid("Invalid invisible repository context");
              }
              try {
                RepositoryName result = RepositoryName.create(name);
                return context == null ? result : result.toNonVisible(context, suffix);
              } catch (Exception e) {
                throw new SerializationException("Invalid repository name", e);
              }
            }));
    registry.add(
        typed(
            PackageIdentifier.class,
            (c, value, out) -> {
              validatePackagePath(value.getPackageFragment());
              c.serialize(value.getRepository(), out);
              c.serialize(value.getPackageFragment(), out);
            },
            (c, in) -> {
              RepositoryName repository = read(c, in, RepositoryName.class);
              PathFragment path = read(c, in, PathFragment.class);
              validatePackagePath(path);
              return PackageIdentifier.create(repository, path);
            }));
    registry.add(
        typed(
            Label.class,
            (c, value, out) -> {
              c.serialize(value.getPackageIdentifier(), out);
              c.serialize(value.getName(), out);
            },
            (c, in) -> {
              PackageIdentifier pkg = read(c, in, PackageIdentifier.class);
              String name = read(c, in, String.class);
              try {
                return Label.create(pkg, name);
              } catch (Exception e) {
                throw new SerializationException("Invalid analysis label", e);
              }
            }));
    registry.add(
        typed(
            BuildConfigurationKey.class,
            (c, value, out) -> c.serialize(value.getOptions(), out),
            (c, in) -> BuildConfigurationKey.create(read(c, in, BuildOptions.class))));
    registry.add(
        typed(
            ConfiguredTargetKey.class,
            (c, value, out) -> {
              c.serialize(value.getLabel(), out);
              c.serialize(value.getConfigurationKey(), out);
              c.serialize(value.getExecutionPlatformLabel(), out);
              out.writeBoolNoTag(value.shouldApplyRuleTransition());
            },
            (c, in) -> {
              admission(c).reserveObjects(1); // Native key builder, before allocation.
              return ConfiguredTargetKey.builder()
                  .setLabel(read(c, in, Label.class))
                  .setConfigurationKey(nullable(c, in, BuildConfigurationKey.class))
                  .setExecutionPlatformLabel(nullable(c, in, Label.class))
                  .setShouldApplyRuleTransition(readBoolean(in))
                  .build();
            }));
    registry.add(
        typed(
            ActionLookupData.class,
            (c, value, out) -> {
              if (!(value.getActionLookupKey() instanceof ConfiguredTargetKey)
                  || value.getActionIndex() < 0) {
                throw invalid("Unsupported action lookup owner/index");
              }
              c.serialize(value.getActionLookupKey(), out);
              out.writeUInt32NoTag(value.getActionIndex());
              out.writeBoolNoTag(value.valueIsShareable());
            },
            (c, in) -> {
              ConfiguredTargetKey key = read(c, in, ConfiguredTargetKey.class);
              int index = in.readUInt32();
              if (index < 0) {
                throw invalid("Negative action index");
              }
              boolean shareable = readBoolean(in);
              if (shareable && !key.mayOwnShareableActions()) {
                throw invalid("Shareable action with unshareable owner");
              }
              return shareable
                  ? ActionLookupData.create(key, index)
                  : ActionLookupData.createUnshareable(key, index);
            }));
    registry.add(
        typed(
            Root.class,
            (c, value, out) -> {
              FileSystem fileSystem = c.getDependency(FileSystem.class);
              if (value.isAbsolute()
                  ? !value.equals(Root.absoluteRoot(fileSystem))
                  : value.asPath().getFileSystem() != fileSystem) {
                throw invalid("Analysis root belongs to another filesystem");
              }
              out.writeBoolNoTag(value.isAbsolute());
              if (!value.isAbsolute()) {
                c.serialize(value.asPath().asFragment(), out);
              }
            },
            (c, in) -> {
              FileSystem fileSystem = c.getDependency(FileSystem.class);
              if (readBoolean(in)) {
                return Root.absoluteRoot(fileSystem);
              }
              PathFragment path = read(c, in, PathFragment.class);
              if (!path.isAbsolute()) {
                throw invalid("Nonabsolute filesystem root");
              }
              admission(c).reserveObjects(1); // Path object, separate from its Root wrapper.
              return Root.fromPath(fileSystem.getPath(path));
            }));
    registry.add(
        typed(
            RootedPath.class,
            (c, value, out) -> {
              c.serialize(value.getRoot(), out);
              c.serialize(value.getRootRelativePath(), out);
            },
            (c, in) -> {
              Root root = read(c, in, Root.class);
              PathFragment relative = read(c, in, PathFragment.class);
              if (relative.containsUplevelReferences()
                  || relative.isAbsolute() != root.isAbsolute()) {
                throw invalid("Invalid rooted path");
              }
              return RootedPath.toRootedPath(root, relative);
            }));
    registry.add(
        typed(
            ArtifactRoot.class,
            NativeAnalysisObjectCodecs::writeArtifactRoot,
            NativeAnalysisObjectCodecs::readArtifactRoot));
    registry.add(
        typed(
            SourceArtifact.class,
            (c, value, out) -> {
              validateSourceArtifact(value.getRoot(), value.getExecPath());
              c.serialize(value.getRoot(), out);
              c.serialize(value.getExecPath(), out);
              writeOwner(c, value.getArtifactOwner(), out);
            },
            (c, in) -> {
              ArtifactRoot root = read(c, in, ArtifactRoot.class);
              PathFragment execPath = read(c, in, PathFragment.class);
              ArtifactOwner owner = readOwner(c, in);
              validateSourceArtifact(root, execPath);
              return new SourceArtifact(root, execPath, owner);
            }));
    registry.add(
        typed(
            DerivedArtifact.class,
            (c, value, out) -> {
              if (value.getClass() != DerivedArtifact.class) {
                throw invalid("Unsupported derived artifact subclass");
              }
              c.serialize(value.getRoot(), out);
              c.serialize(value.getExecPath(), out);
              c.serialize(value.getGeneratingActionKey(), out);
            },
            (c, in) -> {
              ArtifactRoot root = read(c, in, ArtifactRoot.class);
              PathFragment path = read(c, in, PathFragment.class);
              ActionLookupData key = read(c, in, ActionLookupData.class);
              if (root.isSourceRoot()
                  || path.isAbsolute()
                  || path.containsUplevelReferences()
                  || !path.startsWith(root.getExecPath())
                  || path.equals(root.getExecPath())) {
                throw invalid("Invalid ordinary derived artifact path");
              }
              DerivedArtifact artifact =
                  DerivedArtifact.create(root, path, key.getActionLookupKey());
              artifact.setGeneratingActionKey(key);
              return artifact;
            }));
    registry.add(
        typed(
            RepositoryMapping.class,
            (c, value, out) -> {
              c.serialize(value.entries(), out);
              c.serialize(value.contextRepo(), out);
            },
            (c, in) ->
                RepositoryMapping.create(
                    checkedMap(read(c, in, ImmutableMap.class), String.class, RepositoryName.class),
                    read(c, in, RepositoryName.class))));
    registry.add(
        typed(
            Package.Metadata.class,
            NativeAnalysisObjectCodecs::writeMetadata,
            NativeAnalysisObjectCodecs::readMetadata));
    registry.add(
        typed(
            PackageGroupContents.class,
            NativeAnalysisObjectCodecs::writeVisibility,
            NativeAnalysisObjectCodecs::readVisibility));
  }

  private static void writeOwner(SerializationContext c, ArtifactOwner owner, CodedOutputStream out)
      throws SerializationException, IOException {
    if (owner != ArtifactOwner.NULL_OWNER && !(owner instanceof ConfiguredTargetKey)) {
      throw invalid("Unsupported source artifact owner");
    }
    c.serialize(owner, out);
  }

  private static ArtifactOwner readOwner(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    Object owner = c.deserialize(in);
    if (owner == ArtifactOwner.NULL_OWNER || owner instanceof ConfiguredTargetKey) {
      return (ArtifactOwner) owner;
    }
    throw invalid("Unsupported source artifact owner");
  }

  private static void validatePackagePath(PathFragment path) throws SerializationException {
    if (path.isAbsolute()
        || path.containsUplevelReferences()
        || LabelValidator.validatePackageName(path.getPathString()) != null) {
      throw invalid("Invalid package fragment");
    }
  }

  private static void validateSourceArtifact(ArtifactRoot root, PathFragment path)
      throws SerializationException {
    if (!root.isSourceRoot()
        || root.getRoot().isAbsolute()
        || path.isAbsolute()
        || path.containsUplevelReferences()
        || path.isEmpty()) {
      throw invalid("Unsupported source artifact root/path");
    }
    if (root.isExternal() && (path.segmentCount() < 3 || !path.getSegment(0).equals("external"))) {
      throw invalid("Unsupported external source artifact layout");
    }
  }

  private static void writeArtifactRoot(
      SerializationContext c, ArtifactRoot root, CodedOutputStream out)
      throws SerializationException, IOException {
    out.writeUInt32NoTag(root.getRootType().ordinal());
    c.serialize(root.getRoot(), out);
    c.serialize(root.getExecPath(), out);
  }

  private static ArtifactRoot readArtifactRoot(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    ArtifactRoot.RootType type = enumValue(ROOT_TYPES, in.readUInt32());
    Root root = read(c, in, Root.class);
    PathFragment execPath = read(c, in, PathFragment.class);
    if (type != ArtifactRoot.RootType.OUTPUT) {
      if (!execPath.isEmpty()) {
        throw invalid("Source artifact root with execution path");
      }
      return type == ArtifactRoot.RootType.MAIN_SOURCE
          ? ArtifactRoot.asSourceRoot(root)
          : ArtifactRoot.asExternalSourceRoot(root);
    }
    if (root.isAbsolute()
        || execPath.isEmpty()
        || execPath.isAbsolute()
        || execPath.containsUplevelReferences()) {
      throw invalid("Invalid derived artifact root");
    }
    PathFragment physical = root.asPath().asFragment();
    int prefixLength = physical.segmentCount() - execPath.segmentCount();
    if (prefixLength < 0 || !physical.subFragment(prefixLength).equals(execPath)) {
      throw invalid("Derived artifact root does not end with its execution path");
    }
    admission(c).reserveObjects(3);
    return ArtifactRoot.asDerivedRoot(
        root.asPath().getFileSystem().getPath(physical.subFragment(0, prefixLength)),
        type,
        execPath);
  }

  @SuppressWarnings("rawtypes")
  private static void writeNestedSet(SerializationContext c, NestedSet value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (value.isFromStorage() || !value.isReady()) {
      throw invalid("Stored/future nested sets require a separate ownership codec");
    }
    Object children = value.getChildren();
    validateNestedSet(value.getApproxDepth(), children, value.getOwner(), value.getIndex());
    out.writeUInt32NoTag(value.getOrder().ordinal());
    out.writeUInt32NoTag(value.getApproxDepth());
    c.serialize(children, out);
    dagState(c).validate(children, value.getApproxDepth());
    c.serialize(value.getOwner(), out);
    out.writeUInt32NoTag(value.getIndex());
  }

  private static NestedSet<?> readNestedSet(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    Order order = enumValue(ORDERS, in.readUInt32());
    int depth = in.readUInt32();
    // Check the numeric bound before reading even the bounded children.
    if (depth < 0 || depth > dagState(c).maximumDepth) {
      throw invalid("Nested-set depth exceeds limit");
    }
    Object children = c.deserialize(in);
    Object owner = c.deserialize(in);
    int index = in.readUInt32();
    validateNestedSet(depth, children, owner, index);
    dagState(c).validate(children, depth);
    return NestedSet.forDeserialization(order, depth, children, owner, index);
  }

  private static void validateNestedSet(int depth, Object children, Object owner, int index)
      throws SerializationException {
    if (depth < 0
        || depth > MAX_DAG_DEPTH
        || index < 0
        || (owner == null && index != 0)
        || (owner != null
            && !(owner instanceof ConfiguredTargetKey)
            && !(owner instanceof FragmentKey))
        || children == null) {
      throw invalid("Unsupported nested-set metadata");
    }
    if (children == EMPTY_CHILDREN) {
      if (depth != 0 || owner != null) {
        throw invalid("Noncanonical empty nested set");
      }
    } else if (children instanceof Object[] array) {
      if (array.length < 2 || depth < 2) {
        throw invalid("Noncanonical compound nested set");
      }
    } else if (depth != 1) {
      throw invalid("Noncanonical singleton nested-set depth");
    }
  }

  private static void writeArray(SerializationContext c, Object[] value, CodedOutputStream out)
      throws SerializationException, IOException {
    collection(admission(c), value.length, 8, 16);
    out.writeUInt32NoTag(value.length);
    for (Object element : value) {
      if (element == null) {
        throw invalid("Null analysis DAG element");
      }
      c.serialize(element, out);
    }
    dagState(c).record(value);
  }

  private static Object[] readArray(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int length = count(c, in, 8, 16);
    Object[] result = new Object[length];
    for (int i = 0; i < length; i++) {
      result[i] = c.deserialize(in);
      if (result[i] == null) {
        throw invalid("Null analysis DAG element");
      }
    }
    dagState(c).record(result);
    return result;
  }

  @SuppressWarnings("rawtypes")
  private static void writeList(SerializationContext c, ImmutableList value, CodedOutputStream out)
      throws SerializationException, IOException {
    collection(admission(c), value.size(), 8, 32);
    out.writeUInt32NoTag(value.size());
    for (Object element : value) {
      requireListElement(element);
      c.serialize(element, out);
    }
  }

  private static ImmutableList<?> readList(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int size = count(c, in, 16, 64);
    admission(c).reserveObjects(1);
    var result = ImmutableList.builderWithExpectedSize(size);
    for (int i = 0; i < size; i++) {
      Object item = nonnull(c.deserialize(in));
      requireListElement(item);
      result.add(item);
    }
    return result.build();
  }

  @SuppressWarnings("rawtypes")
  private static void writeSet(SerializationContext c, ImmutableSet value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (value instanceof java.util.SortedSet) {
      throw invalid("Sorted analysis set is unsupported");
    }
    collection(admission(c), value.size(), 8, 32);
    out.writeUInt32NoTag(value.size());
    for (Object element : value) {
      requireHashSafeLeaf(element);
      c.serialize(element, out);
    }
  }

  private static ImmutableSet<?> readSet(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int size = count(c, in, 32, 96);
    admission(c).reserveObjects(2);
    var result = ImmutableSet.builderWithExpectedSize(size);
    for (int i = 0; i < size; i++) {
      Object item = nonnull(c.deserialize(in));
      requireHashSafeLeaf(item);
      result.add(item);
    }
    var built = result.build();
    if (built.size() != size) {
      throw invalid("Duplicate analysis set element");
    }
    return built;
  }

  private static final int EMPTY_MAP = 0;
  private static final int LEAF_MAP = 1;
  private static final int TEST_TIMEOUTS = 2;
  private static final int RESOURCE_GROUPS = 3;
  private static final int RESOURCE_AMOUNTS = 4;
  private static final int FRAGMENT_NAMES = 5;
  private static final int STARLARK_RAW_VALUES = 6;
  private static final int STARLARK_TYPES = 7;
  private static final int CUSTOM_EXEC_SCOPES = 8;
  private static final int SCOPE_TYPES = 9;
  private static final int SCOPES = 10;

  private static <T> T enumValue(CodedInputStream in, T[] values)
      throws IOException, SerializationException {
    int index = in.readUInt32();
    if (index < 0 || index >= values.length) {
      throw invalid("Unknown native test enum value");
    }
    return values[index];
  }

  private static int mapShape(ImmutableMap<?, ?> value, NativeBuildOptionsCodec options)
      throws SerializationException {
    if (value instanceof java.util.SortedMap) {
      throw invalid("Sorted analysis map is unsupported");
    }
    if (value.isEmpty()) {
      return EMPTY_MAP;
    }
    var first = value.entrySet().iterator().next();
    int shape =
        first.getKey() instanceof TestTimeout
            ? TEST_TIMEOUTS
            : first.getKey() instanceof TestSize
                ? RESOURCE_GROUPS
                : first.getValue() instanceof Double
                    ? RESOURCE_AMOUNTS
                    : first.getValue() instanceof Class<?>
                        ? FRAGMENT_NAMES
                        : first.getKey() instanceof Label
                            ? labeledMapShape(first.getValue(), options)
                            : LEAF_MAP;
    checkMapSize(shape, value.size());
    for (var entry : value.entrySet()) {
      checkMapEntry(shape, entry.getKey(), entry.getValue());
    }
    return shape;
  }

  private static int labeledMapShape(Object value, NativeBuildOptionsCodec options) {
    if (value instanceof Type<?>) {
      return STARLARK_TYPES;
    }
    if (value instanceof CustomExecScopeValue) {
      return CUSTOM_EXEC_SCOPES;
    }
    if (value instanceof Scope.ScopeType) {
      return SCOPE_TYPES;
    }
    if (value instanceof Scope) {
      return SCOPES;
    }
    return options.supportsSnapshotValues() && isSnapshotRawValue(value)
        ? STARLARK_RAW_VALUES
        : LEAF_MAP;
  }

  private static boolean isSnapshotRawValue(Object value) {
    return value instanceof String
        || value instanceof Boolean
        || value instanceof Integer
        || value instanceof StarlarkInt
        || value instanceof Label
        || value instanceof java.util.List<?>
        || value instanceof java.util.Set<?>;
  }

  private static void checkMapSize(int shape, int size) throws SerializationException {
    if (shape < EMPTY_MAP
        || shape > SCOPES
        || size > MAX_COLLECTION
        || ((shape == EMPTY_MAP) != (size == 0))
        || ((shape == TEST_TIMEOUTS || shape == RESOURCE_GROUPS) && size > 4)) {
      throw invalid("Invalid finite analysis map shape or size");
    }
  }

  private static void checkMapEntry(int shape, Object key, Object value)
      throws SerializationException {
    switch (shape) {
      case LEAF_MAP -> {
        requireHashSafeLeaf(key);
        requireHashSafeLeaf(value);
      }
      case FRAGMENT_NAMES -> {
        if (!(key instanceof String)
            || !(value instanceof Class<?> type)
            || !Fragment.class.isAssignableFrom(type)) {
          throw invalid("Invalid visible fragment map entry");
        }
      }
      case STARLARK_RAW_VALUES -> {
        if (!(key instanceof Label) || !isSnapshotRawValue(value)) {
          throw invalid("Invalid raw Starlark snapshot map entry");
        }
      }
      case STARLARK_TYPES -> {
        if (!(key instanceof Label) || !(value instanceof Type<?>)) {
          throw invalid("Invalid Starlark type map entry");
        }
      }
      case CUSTOM_EXEC_SCOPES -> {
        if (!(key instanceof Label) || !(value instanceof CustomExecScopeValue)) {
          throw invalid("Invalid custom execution scope map entry");
        }
      }
      case SCOPE_TYPES -> {
        if (!(key instanceof Label) || !(value instanceof Scope.ScopeType)) {
          throw invalid("Invalid scope type map entry");
        }
      }
      case SCOPES -> {
        if (!(key instanceof Label) || !(value instanceof Scope)) {
          throw invalid("Invalid project scope map entry");
        }
      }
      case TEST_TIMEOUTS -> {
        if (!(key instanceof TestTimeout) || !(value instanceof Duration)) {
          throw invalid("Invalid native test timeout map entry");
        }
      }
      case RESOURCE_GROUPS -> {
        if (!(key instanceof TestSize) || !(value instanceof ImmutableMap<?, ?> map)) {
          throw invalid("Invalid native test resource group");
        }
        if (map instanceof java.util.SortedMap || map.size() > MAX_COLLECTION) {
          throw invalid("Invalid native test resource amounts");
        }
        for (var amount : map.entrySet()) {
          if (!(amount.getKey() instanceof String) || !(amount.getValue() instanceof Double)) {
            throw invalid("Invalid native test resource amount");
          }
        }
      }
      case RESOURCE_AMOUNTS -> {
        if (!(key instanceof String) || !(value instanceof Double)) {
          throw invalid("Invalid native test resource amount");
        }
      }
      default -> throw invalid("Unexpected empty analysis map entry");
    }
  }

  private static void writeMap(
      SerializationContext c,
      ImmutableMap<?, ?> value,
      CodedOutputStream out,
      NativeBuildOptionsCodec options)
      throws SerializationException, IOException {
    int shape = mapShape(value, options);
    collection(admission(c), value.size(), 16, 32);
    out.writeUInt32NoTag(shape);
    out.writeUInt32NoTag(value.size());
    for (var entry : value.entrySet()) {
      c.serialize(entry.getKey(), out);
      if (shape == STARLARK_RAW_VALUES) {
        options.writeSnapshotStarlark(c, entry.getValue(), out);
      } else {
        c.serialize(entry.getValue(), out);
      }
    }
  }

  private static ImmutableMap<?, ?> readMap(
      DeserializationContext c, CodedInputStream in, NativeBuildOptionsCodec options)
      throws SerializationException, IOException {
    int shape = in.readUInt32();
    if (shape == STARLARK_RAW_VALUES && !options.supportsSnapshotValues()) {
      throw invalid("Raw Starlark maps require snapshot mode");
    }
    int size = count(c, in, 48, 96);
    checkMapSize(shape, size);
    admission(c).reserveObjects(size + 2);
    var result = ImmutableMap.builderWithExpectedSize(size);
    for (int i = 0; i < size; i++) {
      Object key = nonnull(c.deserialize(in));
      Object value =
          nonnull(
              shape == STARLARK_RAW_VALUES
                  ? options.readSnapshotStarlark(c, in)
                  : c.deserialize(in));
      // Finite entry shapes bound direct map nesting to two. Codec call-stack nesting is not
      // structural map nesting: a permitted metadata/key leaf may itself contain other maps.
      // Admission bounds all decoding recursion; reject recursive keys before builder hashing.
      checkMapEntry(shape, key, value);
      result.put(key, value);
    }
    return result.buildOrThrow();
  }

  private static void writeMetadata(
      SerializationContext c, Package.Metadata value, CodedOutputStream out)
      throws SerializationException, IOException {
    c.serialize(value.packageIdentifier(), out);
    c.serialize(value.buildFilename(), out);
    c.serialize(value.buildFileLabel(), out);
    c.serialize(value.workspaceName(), out);
    c.serialize(value.repositoryMapping(), out);
    c.serialize(value.associatedModuleName().orElse(null), out);
    c.serialize(value.associatedModuleVersion().orElse(null), out);
    out.writeUInt32NoTag(
        value.configSettingVisibilityPolicy() == null
            ? 0
            : value.configSettingVisibilityPolicy().ordinal() + 1);
    out.writeBoolNoTag(value.succinctTargetNotFoundErrors());
    c.serialize(value.sourceRoot(), out);
  }

  private static Package.Metadata readMetadata(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    PackageIdentifier pkg = read(c, in, PackageIdentifier.class);
    RootedPath buildPath = read(c, in, RootedPath.class);
    Label label = read(c, in, Label.class);
    String workspace = read(c, in, String.class);
    RepositoryMapping mapping = read(c, in, RepositoryMapping.class);
    String module = nullable(c, in, String.class);
    String version = nullable(c, in, String.class);
    int policy = in.readUInt32();
    var visibility = policy == 0 ? null : enumValue(VISIBILITY_POLICIES, policy - 1);
    boolean succinct = readBoolean(in);
    Root source = read(c, in, Root.class);
    if (!pkg.equals(label.getPackageIdentifier())) {
      throw invalid("Package metadata label differs");
    }
    admission(c).reserveObjects(2);
    return new Package.Metadata(
        pkg,
        buildPath,
        label,
        workspace,
        mapping,
        Optional.ofNullable(module),
        Optional.ofNullable(version),
        visibility,
        succinct,
        source);
  }

  private static void writeVisibility(
      SerializationContext c, PackageGroupContents value, CodedOutputStream out)
      throws SerializationException, IOException {
    c.serialize(value.singlePackagePositives(), out);
    c.serialize(value.allPackagesBeneathPositives(), out);
    out.writeBoolNoTag(value.hasPositiveAllPackages());
    c.serialize(value.singlePackageNegatives(), out);
    c.serialize(value.allPackagesBeneathNegatives(), out);
    out.writeBoolNoTag(value.hasPrivate());
    out.writeBoolNoTag(value.hasNegativeAllPackages());
  }

  private static PackageGroupContents readVisibility(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    ImmutableSet<PackageIdentifier> positive =
        checkedSet(read(c, in, ImmutableSet.class), PackageIdentifier.class);
    ImmutableList<PackageIdentifier> below =
        checkedList(read(c, in, ImmutableList.class), PackageIdentifier.class);
    boolean all = readBoolean(in);
    ImmutableSet<PackageIdentifier> negative =
        checkedSet(read(c, in, ImmutableSet.class), PackageIdentifier.class);
    ImmutableList<PackageIdentifier> negativeBelow =
        checkedList(read(c, in, ImmutableList.class), PackageIdentifier.class);
    return new PackageGroupContents(
        positive, below, all, negative, negativeBelow, readBoolean(in), readBoolean(in));
  }

  private static void writeString(SerializationContext c, String value, CodedOutputStream out)
      throws SerializationException, IOException {
    if (value.length() > MAX_TEXT_BYTES) {
      throw invalid("Analysis text exceeds limit");
    }
    int bytes = 0;
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) {
          throw invalid("Malformed analysis Unicode");
        }
        bytes += 4;
      } else if (Character.isLowSurrogate(ch)) {
        throw invalid("Malformed analysis Unicode");
      } else {
        bytes += ch < 128 ? 1 : ch < 2048 ? 2 : 3;
      }
      if (bytes > MAX_TEXT_BYTES) {
        throw invalid("Analysis UTF-8 exceeds limit");
      }
    }
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(bytes + 16L);
    byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
    out.writeUInt32NoTag(encoded.length);
    out.writeRawBytes(encoded);
  }

  private static String readString(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    int size = in.readUInt32();
    if (size < 0 || size > MAX_TEXT_BYTES) {
      throw invalid("Analysis text length exceeds limit");
    }
    available(in, size);
    admission(c).reserveObjects(5);
    admission(c).reserveBytes(5L * size + 128);
    byte[] bytes = in.readRawBytes(size);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new SerializationException("Invalid analysis UTF-8", e);
    }
  }

  static Admission admission(SerializationDependencyProvider c) throws SerializationException {
    try {
      Admission result = c.getDependency(Admission.class);
      if (result == null) {
        throw invalid("Analysis object codecs require bounded admission");
      }
      return result;
    } catch (NullPointerException e) {
      throw new SerializationException("Analysis object codecs require bounded admission", e);
    }
  }

  static int count(DeserializationContext c, CodedInputStream in, int bytes, int overhead)
      throws SerializationException, IOException {
    int count = in.readUInt32();
    available(in, count);
    collection(admission(c), count, bytes, overhead);
    return count;
  }

  static void collection(Admission a, int count, int bytes, int overhead)
      throws SerializationException {
    if (count < 0 || count > MAX_COLLECTION) {
      throw invalid("Analysis collection exceeds limit");
    }
    a.reserveCollection(count, bytes, overhead);
  }

  private static void available(CodedInputStream in, int bytes) throws SerializationException {
    int remaining = in.getBytesUntilLimit();
    if (bytes < 0 || remaining < 0 || bytes > remaining) {
      throw invalid("Truncated analysis record");
    }
  }

  static boolean readBoolean(CodedInputStream in) throws SerializationException, IOException {
    int value = in.readRawByte() & 255;
    if (value > 1) {
      throw invalid("Noncanonical analysis boolean");
    }
    return value != 0;
  }

  static <T> T enumValue(T[] values, int index) throws SerializationException {
    if (index < 0 || index >= values.length) {
      throw invalid("Unknown analysis enum value");
    }
    return values[index];
  }

  static <T> T read(DeserializationContext c, CodedInputStream in, Class<T> type)
      throws SerializationException, IOException {
    T result = nullable(c, in, type);
    if (result == null) {
      throw invalid("Null analysis field: " + type.getName());
    }
    return result;
  }

  @Nullable
  static <T> T nullable(DeserializationContext c, CodedInputStream in, Class<T> type)
      throws SerializationException, IOException {
    Object result = c.deserialize(in);
    if (result != null && !type.isInstance(result)) {
      throw invalid("Unexpected analysis field type: " + result.getClass().getName());
    }
    return type.cast(result);
  }

  private static Object nonnull(Object value) throws SerializationException {
    if (value == null) {
      throw invalid("Null immutable analysis collection element");
    }
    return value;
  }

  private static void requireListElement(Object value) throws SerializationException {
    if (value instanceof PackageGroupContents) {
      return;
    }
    requireHashSafeLeaf(value);
  }

  /** Reject recursively hashed containers before Guava builders can call their hashCode. */
  private static void requireHashSafeLeaf(Object value) throws SerializationException {
    if (value instanceof String
        || value instanceof Label
        || value instanceof PackageIdentifier
        || value instanceof RepositoryName
        || value instanceof PathFragment
        || value instanceof ConfiguredTargetKey
        || value instanceof BuildConfigurationKey
        || value instanceof ActionLookupData
        || value instanceof Artifact
        || value instanceof Root
        || value instanceof RootedPath
        || value instanceof ArtifactRoot
        || value instanceof Package.Metadata
        || value instanceof NestedSet<?>) {
      return;
    }
    throw invalid("Unsupported recursive or unknown analysis collection element");
  }

  @SuppressWarnings("unchecked")
  static <T> ImmutableList<T> checkedList(ImmutableList<?> value, Class<T> type)
      throws SerializationException {
    for (Object item : value) {
      if (!type.isInstance(item)) {
        throw invalid("Analysis list element type");
      }
    }
    return (ImmutableList<T>) value;
  }

  @SuppressWarnings("unchecked")
  private static <T> ImmutableSet<T> checkedSet(ImmutableSet<?> value, Class<T> type)
      throws SerializationException {
    for (Object item : value) {
      if (!type.isInstance(item)) {
        throw invalid("Analysis set element type");
      }
    }
    return (ImmutableSet<T>) value;
  }

  @SuppressWarnings("unchecked")
  private static <K, V> ImmutableMap<K, V> checkedMap(
      ImmutableMap<?, ?> value, Class<K> keyType, Class<V> valueType)
      throws SerializationException {
    for (var entry : value.entrySet()) {
      if (!keyType.isInstance(entry.getKey()) || !valueType.isInstance(entry.getValue())) {
        throw invalid("Analysis map element type");
      }
    }
    return (ImmutableMap<K, V>) value;
  }

  static SerializationException invalid(String message) {
    return new SerializationException(message);
  }

  @FunctionalInterface
  interface Encoder<T> {
    void write(SerializationContext c, T value, CodedOutputStream out)
        throws SerializationException, IOException;
  }

  @FunctionalInterface
  interface Decoder<T> {
    T read(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException;
  }

  static <T> ObjectCodec<T> typed(Class<T> type, Encoder<T> encoder, Decoder<T> decoder) {
    return new ObjectCodec<>() {
      @Override
      public Class<T> getEncodedClass() {
        return type;
      }

      @Override
      public boolean autoRegister() {
        return false;
      }

      @Override
      public void serialize(SerializationContext c, T value, CodedOutputStream out)
          throws SerializationException, IOException {
        admission(c);
        try {
          encoder.write(c, value, out);
        } catch (RuntimeException e) {
          throw new SerializationException("Invalid native analysis " + type.getName(), e);
        }
      }

      @Override
      public T deserialize(DeserializationContext c, CodedInputStream in)
          throws SerializationException, IOException {
        admission(c);
        try {
          return decoder.read(c, in);
        } catch (RuntimeException e) {
          throw new SerializationException("Invalid native analysis " + type.getName(), e);
        }
      }
    };
  }
}
