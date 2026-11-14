// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.devtools.build.lib.analysis.config.BuildOptionDetails;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.ExecutionInfoModifier;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.PerLabelOptions;
import com.google.devtools.build.lib.analysis.config.RunUnder;
import com.google.devtools.build.lib.analysis.test.TestShardingStrategy;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.LabelSyntaxException;
import com.google.devtools.build.lib.packages.TestSize;
import com.google.devtools.build.lib.packages.TestTimeout;
import com.google.devtools.build.lib.rules.apple.DottedVersion;
import com.google.devtools.build.lib.skyframe.config.PlatformMappingKey;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.devtools.build.lib.util.EnvVar;
import com.google.devtools.build.lib.util.Pair;
import com.google.devtools.build.lib.util.RegexFilter;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.common.options.OptionDefinition;
import com.google.devtools.common.options.OptionMetadataTag;
import com.google.devtools.common.options.Options;
import com.google.devtools.common.options.OptionsClass;
import com.google.devtools.common.options.OptionsParsingException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.PatternSyntaxException;
import javax.annotation.Nullable;
import net.starlark.java.eval.Sequence;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkInt;
import net.starlark.java.eval.StarlarkList;
import net.starlark.java.eval.StarlarkSet;
import net.starlark.java.eval.Tuple;

/**
 * Full local BuildOptions records for an explicitly supplied, finite native option schema.
 *
 * <p>Every option field is stored, including null and default values. No live baseline, checksum
 * lookup, dynamic codec, class name loading, or shared-value service participates in restoration.
 * The supplied classes are trusted configuration of this codec, never names from a record. Their
 * OptionDefinitions establish the finite field/enum schema. Unknown value shapes fail explicitly.
 * Register with {@link #registerWith} so native option occurrences, paths, filters, dotted versions
 * and identity-sensitive sharding strategies share the enclosing operation's memo. Other fields are
 * restored by their typed value semantics; this codec does not claim general identity preservation
 * for every inner collection or scalar.
 *
 * <p>{@link #forSnapshots} is an additional, schema-bound mode for quiescent native option
 * snapshots. Its admitted operation-local holders preserve finite mutable/immutable container
 * behavior and exposed occurrence identity. Independently escaped backing arrays of fixed-size list
 * views and backing delegates of native converter-produced unmodifiable maps are outside that
 * boundary; there is no reflective private-delegate codec. Unknown implementations reject.
 * PlatformMappingKey retains its native interner: DEFAULT's path is a registered constant, while
 * restoration rejects a warm explicit key that substitutes a different recorded path occurrence.
 * Such warm keys remain an explicit limitation for complete native graph coverage.
 *
 * <p>The admission bounds typed-value visits, recursion, collection slots, and explicit allocation
 * requests. They are not a proof of total JVM heap usage: native option construction/normalization,
 * interners, and regex implementations still require separate ownership accounting.
 */
public final class NativeBuildOptionsCodec implements ObjectCodec<BuildOptions> {
  private static final int VERSION = 7;
  private static final int MAX_CLASSES = 64;
  private static final int MAX_FIELDS = 1024;
  private static final Shape STRING = new Shape(String.class, null, null);
  private static final Shape LABEL = new Shape(Label.class, null, null);
  private static final Shape PATH = new Shape(PathFragment.class, null, null);
  private static final Shape STRINGS = new Shape(List.class, STRING, null);
  private static final Shape REGEX = new Shape(RegexFilter.class, null, null);
  private static final Shape BOOLEAN = new Shape(Boolean.class, null, null);
  private static final Shape INTEGER = new Shape(Integer.class, null, null);
  private static final Shape LONG = new Shape(Long.class, null, null);
  private static final Shape DOUBLE = new Shape(Double.class, null, null);
  private static final Shape STARLARK_INTEGER = new Shape(StarlarkInt.class, null, null);
  private static final Shape STARLARK_SET = new Shape(StarlarkSet.class, null, null);
  private static final Class<?> NATIVE_MODIFIER_CLASS = nativeModifierClass();
  private static final Class<?> UNMODIFIABLE_MAP_CLASS =
      Collections.unmodifiableMap(new LinkedHashMap<>()).getClass();
  private static final Class<?> ARRAY_LIST_VIEW_CLASS = Arrays.asList("one").getClass();
  private static final Class<?> GUAVA_ENTRY_CLASS = Maps.immutableEntry("key", "value").getClass();
  private static final ImmutableSet<Class<?>> IMMUTABLE_LIST_CLASSES =
      ImmutableSet.of(
          ImmutableList.of().getClass(),
          ImmutableList.of("one").getClass(),
          ImmutableList.of("one", "two").getClass(),
          ImmutableList.of("one", "two", "three").subList(0, 2).getClass(),
          ImmutableList.of("one", "two").reverse().getClass());
  private static final ImmutableSet<Class<?>> JDK_LIST_CLASSES =
      ImmutableSet.of(List.of().getClass(), List.of("one").getClass());
  private static final Class<?> SINGLETON_LIST_CLASS = Collections.singletonList("one").getClass();
  private static final Class<?> EMPTY_LIST_CLASS = Collections.emptyList().getClass();
  private final ImmutableList<FragmentSchema> fragments;
  private final ImmutableMap<Class<? extends FragmentOptions>, Integer> fragmentIds;
  private final byte[] schemaDigest;
  private final int maximumTextBytes;
  private final int maximumElements;
  private final boolean memoizeConfigurationCollections;
  private final boolean snapshotValues;
  private final ImmutableList<Shape> snapshotShapes;
  private final ImmutableMap<Shape, Integer> snapshotShapeIds;

  /** runtimeIdentity is the outer envelope's SHA-256 identity of the pinned implementation. */
  public NativeBuildOptionsCodec(
      Iterable<Class<? extends FragmentOptions>> classes, String runtimeIdentity) {
    this(classes, runtimeIdentity, 65536, 4096, false);
  }

  /**
   * Opts into immutable string/label lists and finite TestConfiguration map shapes in the shared
   * memo.
   *
   * <p>The caller must register the audited shared immutable-list/map, string, label, enum,
   * Duration and Double codecs in that same registry. Ordinary mutable collections retain the
   * inline form.
   */
  public NativeBuildOptionsCodec(
      Iterable<Class<? extends FragmentOptions>> classes,
      String runtimeIdentity,
      boolean memoizeConfigurationCollections) {
    this(classes, runtimeIdentity, 65536, 4096, memoizeConfigurationCollections);
  }

  public NativeBuildOptionsCodec(
      Iterable<Class<? extends FragmentOptions>> classes,
      String runtimeIdentity,
      int maximumTextBytes,
      int maximumElements) {
    this(classes, runtimeIdentity, maximumTextBytes, maximumElements, false);
  }

  public NativeBuildOptionsCodec(
      Iterable<Class<? extends FragmentOptions>> classes,
      String runtimeIdentity,
      int maximumTextBytes,
      int maximumElements,
      boolean memoizeConfigurationCollections) {
    this(
        classes,
        runtimeIdentity,
        maximumTextBytes,
        maximumElements,
        memoizeConfigurationCollections,
        false);
  }

  /** Exact finite raw snapshot values in a separately admitted, operation-local identity domain. */
  public static NativeBuildOptionsCodec forSnapshots(
      Iterable<Class<? extends FragmentOptions>> classes, String runtimeIdentity) {
    return forSnapshots(classes, runtimeIdentity, 65536, 4096);
  }

  public static NativeBuildOptionsCodec forSnapshots(
      Iterable<Class<? extends FragmentOptions>> classes,
      String runtimeIdentity,
      int maximumTextBytes,
      int maximumElements) {
    return new NativeBuildOptionsCodec(
        classes, runtimeIdentity, maximumTextBytes, maximumElements, true, true);
  }

  private NativeBuildOptionsCodec(
      Iterable<Class<? extends FragmentOptions>> classes,
      String runtimeIdentity,
      int maximumTextBytes,
      int maximumElements,
      boolean memoizeConfigurationCollections,
      boolean snapshotValues) {
    if (maximumTextBytes < 64
        || maximumTextBytes > 1048576
        || maximumElements < 1
        || maximumElements > 65536) {
      throw new IllegalArgumentException("Invalid strict options limits");
    }
    if (runtimeIdentity == null || !runtimeIdentity.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException(
          "Strict native options require a pinned runtime SHA-256 identity");
    }
    this.maximumTextBytes = maximumTextBytes;
    this.maximumElements = maximumElements;
    this.memoizeConfigurationCollections = memoizeConfigurationCollections;
    this.snapshotValues = snapshotValues;
    var ordered = new ArrayList<Class<? extends FragmentOptions>>();
    for (var type : classes) {
      if (ordered.size() == MAX_CLASSES || ordered.contains(Objects.requireNonNull(type))) {
        throw new IllegalArgumentException("Too many or duplicate native option classes");
      }
      ordered.add(type);
    }
    ordered.sort(Comparator.comparing(Class::getName));
    var schemas = ImmutableList.<FragmentSchema>builder();
    var ids = ImmutableMap.<Class<? extends FragmentOptions>, Integer>builder();
    MessageDigest digest = digest();
    schemaText(digest, "strict-native-build-options-v7");
    schemaText(digest, "shared-configuration-collections=" + memoizeConfigurationCollections);
    schemaText(digest, "raw-snapshot-values=" + snapshotValues);
    schemaText(digest, runtimeIdentity);
    schemaText(digest, System.getProperty("java.runtime.version", "unknown"));
    schemaText(digest, System.getProperty("java.vm.name", "unknown"));
    schemaText(digest, System.getProperty("java.vm.version", "unknown"));
    schemaText(digest, System.getProperty("os.name", "unknown"));
    int fragmentId = 0;
    for (var type : ordered) {
      if (!type.isAnnotationPresent(OptionsClass.class)) {
        throw new IllegalArgumentException(
            "Strict native options require generated OptionsClass schema");
      }
      var definitions = OptionDefinition.getOptionDefinitions(type);
      if (definitions.size() > MAX_FIELDS) {
        throw new IllegalArgumentException("Too many native option fields");
      }
      var fields = ImmutableList.<Field>builder();
      schemaText(digest, type.getName());
      schemaText(digest, Integer.toString(definitions.size()));
      String previous = null;
      for (var definition : definitions) {
        String name = definition.getOptionName();
        if (previous != null && previous.compareTo(name) >= 0) {
          throw new IllegalArgumentException("Native option fields are not strictly ordered");
        }
        Shape shape = shape(definition.getFieldSingularType(), 0);
        if (definition.allowsMultiple()) {
          shape = new Shape(List.class, shape, null);
        }
        fields.add(new Field(definition, shape));
        schemaText(digest, name);
        schemaText(digest, shape.identity());
        schemaText(digest, definition.getUnparsedDefaultValue());
        schemaText(digest, definition.getConverter().getClass().getName());
        if (snapshotValues) {
          schemaText(digest, definition.getOldOptionName());
          for (OptionMetadataTag tag : definition.getOptionMetadataTags()) {
            schemaText(digest, tag.name());
          }
        }
        previous = name;
      }
      // Only the generated native implementation of an allowlisted options class is accepted.
      // This fixed schema metadata retains no options instance or runtime baseline.
      Class<?> implementation = Options.getDefaults(type).getClass();
      schemaText(digest, implementation.getName());
      ids.put(type, fragmentId++);
      schemas.add(new FragmentSchema(type, implementation, fields.build()));
    }
    fragments = schemas.build();
    fragmentIds = ids.buildOrThrow();
    var snapshotShapeMap = new LinkedHashMap<Shape, Integer>();
    for (var fragment : fragments) {
      for (var field : fragment.fields()) {
        addSnapshotShape(snapshotShapeMap, field.shape());
      }
    }
    for (Shape shape :
        ImmutableList.of(
            STRING, LABEL, STRINGS, REGEX, BOOLEAN, INTEGER, STARLARK_INTEGER, STARLARK_SET)) {
      addSnapshotShape(snapshotShapeMap, shape);
    }
    snapshotShapes = ImmutableList.copyOf(snapshotShapeMap.keySet());
    snapshotShapeIds = ImmutableMap.copyOf(snapshotShapeMap);
    schemaDigest = digest.digest();
  }

  public String formatId() {
    return "strict-native-build-options-v7:" + HexFormat.of().formatHex(schemaDigest);
  }

  public boolean supportsSnapshotValues() {
    return snapshotValues;
  }

  /** Registers the finite options and identity-sensitive scalar codecs into one operation memo. */
  public void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(this);
    registry.add(new FragmentOptionsCodec());
    registry.add(new PathFragmentCodec());
    registry.add(new RegexFilterCodec());
    registry.add(new DottedVersionCodec());
    registry.add(new DottedVersionOptionCodec());
    registry.add(new TestShardingStrategyCodec());
    if (snapshotValues) {
      registry.add(new RawSnapshotCodec());
      registry.addReferenceConstant(PlatformMappingKey.DEFAULT.getWorkspaceRelativeMappingPath());
    }
  }

  private static Shape memoShape(Shape shape) {
    Class<?> type = shape.type();
    return type == boolean.class
        ? BOOLEAN
        : type == int.class
            ? INTEGER
            : type == long.class ? LONG : type == double.class ? DOUBLE : shape;
  }

  private static Class<?> nativeModifierClass() {
    try {
      return new ExecutionInfoModifier.Converter().convert("").getClass();
    } catch (OptionsParsingException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static int snapshotListKind(List<?> value) throws SerializationException {
    if (IMMUTABLE_LIST_CLASSES.contains(value.getClass())) {
      return 0;
    }
    if (value.getClass() == ArrayList.class) {
      return 1;
    }
    if (value.getClass() == ARRAY_LIST_VIEW_CLASS) {
      return 2;
    }
    if (JDK_LIST_CLASSES.contains(value.getClass())) {
      return 3;
    }
    if (value instanceof StarlarkList<?> list && list.isImmutable()) {
      return 4;
    }
    if (value instanceof Tuple) {
      return 5;
    }
    if (value.getClass() == SINGLETON_LIST_CLASS) {
      return 6;
    }
    if (value.getClass() == EMPTY_LIST_CLASS) {
      return 7;
    }
    throw failure(
        "Unsupported raw native option list implementation: " + value.getClass().getName());
  }

  private static int snapshotMapKind(Map<?, ?> value) throws SerializationException {
    if (value instanceof ImmutableMap<?, ?> && !(value instanceof java.util.SortedMap<?, ?>)) {
      return 0;
    }
    if (value.getClass() == LinkedHashMap.class) {
      return 1;
    }
    if (value.getClass() == EnumMap.class) {
      return 2;
    }
    if (value.getClass() == UNMODIFIABLE_MAP_CLASS) {
      return 3;
    }
    throw failure(
        "Unsupported raw native option map implementation: " + value.getClass().getName());
  }

  private static int snapshotEntryKind(Map.Entry<?, ?> value) throws SerializationException {
    if (value.getClass() == GUAVA_ENTRY_CLASS) {
      return 0;
    }
    if (value.getClass() == AbstractMap.SimpleImmutableEntry.class) {
      return 1;
    }
    if (value.getClass() == AbstractMap.SimpleEntry.class) {
      return 2;
    }
    throw failure("Unsupported raw native option entry implementation");
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static Map<Object, Object> newEnumMap(Class<?> type) {
    return new EnumMap(type);
  }

  private static void addSnapshotShape(Map<Shape, Integer> shapes, Shape shape) {
    shape = memoShape(shape);
    if (!shapes.containsKey(shape)) {
      shapes.put(shape, shapes.size());
    }
    if (shape.first() != null) {
      addSnapshotShape(shapes, shape.first());
    }
    if (shape.second() != null) {
      addSnapshotShape(shapes, shape.second());
    }
  }

  private RawOptionValueState snapshotState(SerializationDependencyProvider context)
      throws SerializationException {
    if (!snapshotValues) {
      throw failure("Raw snapshot values require the explicit snapshot schema");
    }
    RawOptionValueState state = context.getDependency(RawOptionValueState.class);
    if (state == null) {
      throw failure("Raw snapshot values require an admitted operation resource");
    }
    state.bind(requireAdmission(context), this);
    return state;
  }

  private final class RawSnapshotCodec implements ObjectCodec<RawOptionValueState.Value> {
    @Override
    public Class<RawOptionValueState.Value> getEncodedClass() {
      return RawOptionValueState.Value.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext c, RawOptionValueState.Value value, CodedOutputStream out)
        throws SerializationException, IOException {
      RawOptionValueState state = snapshotState(c);
      if (value.owner != state) {
        throw failure("Raw option holder belongs to a different operation");
      }
      if (value.shape < 0 || value.shape >= snapshotShapes.size() || value.writing) {
        throw failure("Invalid or cyclic raw option value");
      }
      value.writing = true;
      try {
        out.writeUInt32NoTag(value.shape);
        writeValueInline(c, out, snapshotShapes.get(value.shape), value.raw, requireAdmission(c));
      } finally {
        value.writing = false;
      }
    }

    @Override
    public RawOptionValueState.Value deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      RawOptionValueState state = snapshotState(c);
      int id = in.readUInt32();
      if (id < 0 || id >= snapshotShapes.size()) {
        throw failure("Unknown raw native option shape");
      }
      Admission admission = requireAdmission(c);
      admission.reserveBytes(40);
      Object raw = readValueInline(c, in, snapshotShapes.get(id), admission);
      if (raw == null) {
        throw failure("Null raw native option holder");
      }
      return new RawOptionValueState.Value(state, raw, id);
    }
  }

  /** Native options and Apple fragments may point at the same exact version occurrence. */
  private final class DottedVersionCodec implements ObjectCodec<DottedVersion> {
    @Override
    public Class<DottedVersion> getEncodedClass() {
      return DottedVersion.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, DottedVersion value, CodedOutputStream out)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      String text = value.toString();
      checkVersion(text, admission);
      writeText(out, text, admission);
    }

    @Override
    public DottedVersion deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      String text = readText(in, admission);
      int components = checkVersion(text, admission);
      // Native parsing allocates a component for each numeric part and two list containers.
      // Matcher, string/native implementation overhead remains outside the declared heap scope.
      admission.reserveObjects(components + 2);
      admission.reserveBytes(32);
      try {
        return DottedVersion.fromString(text);
      } catch (DottedVersion.InvalidDottedVersionException e) {
        throw new SerializationException("Invalid dotted version", e);
      }
    }
  }

  private static final class DottedVersionOptionCodec implements ObjectCodec<DottedVersion.Option> {
    @Override
    public Class<DottedVersion.Option> getEncodedClass() {
      return DottedVersion.Option.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, DottedVersion.Option value, CodedOutputStream out)
        throws SerializationException, IOException {
      requireAdmission(context);
      context.serialize(value.get(), out);
    }

    @Override
    public DottedVersion.Option deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      Object value = context.deserialize(in);
      if (!(value instanceof DottedVersion version)) {
        throw failure("Expected native dotted version memo value");
      }
      admission.reserveBytes(24);
      return DottedVersion.option(version);
    }
  }

  /**
   * Exact pattern inputs, shared with materialized fragments rather than reparsed converter text.
   */
  private final class RegexFilterCodec implements ObjectCodec<RegexFilter> {
    @Override
    public Class<RegexFilter> getEncodedClass() {
      return RegexFilter.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, RegexFilter filter, CodedOutputStream out)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      admission.reserveObjects(1);
      RegexFilter.SerializationData data = filter.serializationData();
      checkPattern(data.inclusion());
      checkPattern(data.exclusion());
      writeValue(context, out, STRING, data.inclusion(), admission);
      writeValue(context, out, STRING, data.exclusion(), admission);
      writeValue(context, out, STRING, data.originalInput(), admission);
    }

    @Override
    public RegexFilter deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      String include = (String) readValue(context, in, STRING, admission);
      String exclude = (String) readValue(context, in, STRING, admission);
      String original = (String) readValue(context, in, STRING, admission);
      checkPattern(include);
      checkPattern(exclude);
      admission.reserveObjects(1 + (include == null ? 0 : 1) + (exclude == null ? 0 : 1));
      admission.reserveBytes(32);
      try {
        return RegexFilter.fromSerializationData(
            new RegexFilter.SerializationData(include, exclude, original));
      } catch (PatternSyntaxException e) {
        throw new SerializationException("Invalid option regex", e);
      }
    }
  }

  /** One finite schema, shared by BuildOptions and fragments retaining the same options leaf. */
  private final class FragmentOptionsCodec implements ObjectCodec<FragmentOptions> {
    @Override
    public Class<FragmentOptions> getEncodedClass() {
      return FragmentOptions.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, FragmentOptions options, CodedOutputStream out)
        throws SerializationException, IOException {
      try {
        Admission admission = requireAdmission(context);
        int id = fragmentId(options);
        FragmentSchema schema = fragments.get(id);
        writeHeader(out);
        out.writeUInt32NoTag(id);
        out.writeUInt32NoTag(schema.fields().size());
        reserveCollection(admission, schema.fields().size());
        for (Field field : schema.fields()) {
          writeValue(context, out, field.shape(), field.definition().getValue(options), admission);
        }
        admission.reserveObjects(1);
        requireSameFields(schema, options, options.getNormalized());
      } catch (RuntimeException e) {
        throw new SerializationException("Invalid strict native options leaf", e);
      }
    }

    @Override
    public FragmentOptions deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      try {
        Admission admission = requireAdmission(context);
        readHeader(in, admission);
        int id = in.readUInt32();
        if (id < 0 || id >= fragments.size()) {
          throw failure("Unknown native option fragment");
        }
        FragmentSchema schema = fragments.get(id);
        int fields = readCount(in, admission);
        if (fields != schema.fields().size()) {
          throw failure("Native option field count differs");
        }
        // The memo context has admitted this options object before invoking the codec.
        FragmentOptions options = Options.getDefaults(schema.type());
        for (Field field : schema.fields()) {
          Object decoded = readValue(context, in, field.shape(), admission);
          field.definition().setValue(options, decoded);
        }
        fragmentId(options); // Exact generated implementation, not only its advertised class.
        admission.reserveObjects(1);
        requireSameFields(schema, options, options.getNormalized());
        return options;
      } catch (RuntimeException e) {
        throw new SerializationException("Invalid strict native options leaf", e);
      }
    }
  }

  /** Registered once for both options and other fields in the enclosing finite registry. */
  private final class PathFragmentCodec implements ObjectCodec<PathFragment> {
    @Override
    public Class<PathFragment> getEncodedClass() {
      return PathFragment.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, PathFragment path, CodedOutputStream out)
        throws SerializationException, IOException {
      writeText(out, path.getPathString(), requireAdmission(context));
    }

    @Override
    public PathFragment deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      admission.reserveBytes(24);
      return readPath(in, admission);
    }
  }

  private int fragmentId(FragmentOptions options) throws SerializationException {
    Integer id = fragmentIds.get(options.getOptionsClass());
    if (id == null) {
      throw failure("Unknown native option fragment");
    }
    if (options.getClass() != fragments.get(id).implementation()) {
      throw failure("Unexpected native option implementation/subclass");
    }
    return id;
  }

  private void writeHeader(CodedOutputStream out) throws IOException {
    out.writeUInt32NoTag(VERSION);
    out.writeRawBytes(schemaDigest);
  }

  private void readHeader(CodedInputStream in, Admission admission)
      throws SerializationException, IOException {
    if (in.readUInt32() != VERSION) {
      throw failure("Unknown native options record version");
    }
    requireAvailable(in, schemaDigest.length);
    admission.reserveBytes(schemaDigest.length);
    if (!Arrays.equals(in.readRawBytes(schemaDigest.length), schemaDigest)) {
      throw failure("Native option schema differs");
    }
  }

  /**
   * Forced strategies intentionally use native Object identity equality. A fresh operation must
   * preserve shared versus distinct occurrences across configurations without interning equal data.
   */
  private static final class TestShardingStrategyCodec
      implements ObjectCodec<TestShardingStrategy> {
    private static final ImmutableSet<Class<? extends TestShardingStrategy>> IMPLEMENTATIONS =
        ImmutableSet.of(
            TestShardingStrategy.fromSerializationCode(-1).getClass(),
            TestShardingStrategy.fromSerializationCode(-2).getClass(),
            TestShardingStrategy.fromSerializationCode(0).getClass());

    @Override
    public Class<TestShardingStrategy> getEncodedClass() {
      return TestShardingStrategy.class;
    }

    @Override
    public ImmutableSet<Class<? extends TestShardingStrategy>> additionalEncodedClasses() {
      return IMPLEMENTATIONS;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, TestShardingStrategy strategy, CodedOutputStream out)
        throws SerializationException, IOException {
      requireAdmission(context);
      try {
        out.writeSInt32NoTag(TestShardingStrategy.serializationCode(strategy));
      } catch (RuntimeException e) {
        throw new SerializationException("Invalid native test sharding strategy", e);
      }
    }

    @Override
    public TestShardingStrategy deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = requireAdmission(context);
      int code = in.readSInt32();
      if (code < -2) {
        throw failure("Invalid native test sharding strategy code");
      }
      if (code >= 0) {
        admission.reserveBytes(16);
      }
      return TestShardingStrategy.fromSerializationCode(code);
    }
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public Class<BuildOptions> getEncodedClass() {
    return BuildOptions.class;
  }

  @Override
  public void serialize(SerializationContext context, BuildOptions value, CodedOutputStream out)
      throws SerializationException, IOException {
    try {
      write(context, value, out);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid strict native options value", e);
    }
  }

  private void write(SerializationContext context, BuildOptions value, CodedOutputStream out)
      throws SerializationException, IOException {
    Admission admission = requireAdmission(context);
    if (snapshotValues) {
      snapshotState(context);
    }
    writeHeader(out);
    int count = value.getNativeOptions().size();
    reserveCollection(admission, count);
    out.writeUInt32NoTag(count);
    int previous = -1;
    for (FragmentOptions options : value.getNativeOptions()) {
      int id = fragmentId(options);
      if (id <= previous) {
        throw failure("Unknown or unordered native option fragment");
      }
      context.serialize(options, out);
      previous = id;
    }
    if (snapshotValues) {
      validateSnapshotMap(value.getStarlarkOptions(), admission, true);
      context.serialize(value.getStarlarkOptions(), out);
    } else {
      count = value.getStarlarkOptions().size();
      reserveCollection(admission, count);
      out.writeUInt32NoTag(count);
      Label prior = null;
      for (var entry : value.getStarlarkOptions().entrySet()) {
        if (prior != null && prior.compareTo(entry.getKey()) >= 0) {
          throw failure("Starlark option labels are not strictly ordered");
        }
        writeValue(context, out, LABEL, entry.getKey(), admission);
        writeStarlark(context, out, entry.getValue(), admission);
        prior = entry.getKey();
      }
    }
    // The recursive typed traversal above must validate limits before native checksum code walks
    // the same values. In particular, a cyclic/deep Starlark list must not reach fingerprinting.
    writeText(out, value.checksum(), admission);
  }

  @Override
  public BuildOptions deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    try {
      return read(context, in);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid strict native options record", e);
    }
  }

  private BuildOptions read(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    Admission admission = requireAdmission(context);
    if (snapshotValues) {
      snapshotState(context);
    }
    readHeader(in, admission);
    int count = readCount(in, admission);
    if (count > fragments.size()) {
      throw failure("Too many native option fragments");
    }
    admission.reserveObjects(1);
    BuildOptions.Builder builder = BuildOptions.builder();
    int previous = -1;
    for (int i = 0; i < count; i++) {
      Object decoded = context.deserialize(in);
      if (!(decoded instanceof FragmentOptions options)) {
        throw failure("Expected native options memo leaf");
      }
      int id = fragmentId(options);
      if (id <= previous) {
        throw failure("Unknown, duplicate or unordered native option fragment");
      }
      // Core/Platform/Test normalization can return an equal clone. Validate without replacing
      // the memoized occurrence shared with any decoded fragment or another BuildOptions.
      admission.reserveObjects(1);
      builder.addNormalizedFragmentOptionsForSerialization(options);
      previous = id;
    }
    ImmutableMap<Label, Object> starlarkSnapshot = null;
    if (snapshotValues) {
      Object decoded = context.deserialize(in);
      if (!(decoded instanceof ImmutableMap<?, ?> map)) {
        throw failure("Expected shared native Starlark options map");
      }
      validateSnapshotMap(map, admission, true);
      @SuppressWarnings("unchecked")
      ImmutableMap<Label, Object> checked = (ImmutableMap<Label, Object>) map;
      starlarkSnapshot = checked;
    } else {
      count = readCount(in, admission);
      Label prior = null;
      for (int i = 0; i < count; i++) {
        Label label = (Label) readValue(context, in, LABEL, admission);
        if (label == null || (prior != null && prior.compareTo(label) >= 0)) {
          throw failure("Null, duplicate or unordered Starlark option label");
        }
        builder.addStarlarkOption(label, readStarlark(context, in, admission));
        prior = label;
      }
    }
    String checksum = readText(in, admission);
    if (!checksum.matches("[0-9a-f]{64}")) {
      throw failure("Malformed native options checksum");
    }
    BuildOptions result =
        snapshotValues
            ? builder.buildWithStarlarkOptionsForSerialization(starlarkSnapshot)
            : builder.build();
    if (!result.checksum().equals(checksum)) {
      throw failure("Native options checksum mismatch after full reconstruction");
    }
    return result;
  }

  private record Field(OptionDefinition definition, Shape shape) {}

  void writeDetails(SerializationContext c, BuildOptionDetails details, CodedOutputStream out)
      throws SerializationException, IOException {
    snapshotState(c);
    Admission a = requireAdmission(c);
    a.reserveObjects(1); // Native immutable key-set view, if not already materialized.
    var names = details.nativeOptionNamesForSerialization();
    reserveCollection(a, names.size());
    SnapshotSequence sequence = newSnapshotSequence(a);
    writeHeader(out);
    out.writeUInt32NoTag(names.size());
    for (String name : names) {
      Class<? extends FragmentOptions> type = details.getOptionClass(name);
      Integer classId = fragmentIds.get(type);
      if (classId == null) {
        throw failure("Unknown native option snapshot class");
      }
      var fields = fragments.get(classId).fields();
      int index = -1;
      for (int i = 0; i < fields.size(); i++) {
        if (fields.get(i).definition().getOptionName().equals(name)) {
          index = i;
          break;
        }
      }
      Field field = sequence.accept(classId, index);
      if (details.allowsMultipleValues(name) != field.definition().allowsMultiple()) {
        throw failure("Native option snapshot multiplicity differs");
      }
      out.writeUInt32NoTag(classId);
      out.writeUInt32NoTag(index);
      writeValue(c, out, field.shape(), details.getOptionValue(name), a);
    }
    sequence.finish();
    validateSnapshotOldNames(details.oldNamesForSerialization(), sequence, a);
    c.serialize(details.oldNamesForSerialization(), out);
    validateSnapshotMap(details.starlarkOptionsForSerialization(), a, false);
    c.serialize(details.starlarkOptionsForSerialization(), out);
  }

  BuildOptionDetails readDetails(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    snapshotState(c);
    Admission a = requireAdmission(c);
    readHeader(in, a);
    int entries = readCount(in, a);
    a.reserveCollection(entries, 48, 64);
    a.reserveObjects(entries + 2);
    var builder = BuildOptionDetails.serializationBuilder(entries);
    SnapshotSequence sequence = newSnapshotSequence(a);
    for (int i = 0; i < entries; i++) {
      int classId = in.readUInt32();
      int fieldId = in.readUInt32();
      Field field = sequence.accept(classId, fieldId);
      Object value = readValue(c, in, field.shape(), a);
      builder.add(
          field.definition().getOptionName(),
          fragments.get(classId).type(),
          value,
          field.definition().allowsMultiple());
    }
    sequence.finish();
    Object decodedNames = c.deserialize(in);
    if (!(decodedNames instanceof ImmutableMap<?, ?> oldNames)) {
      throw failure("Expected recorded native old-name map");
    }
    validateSnapshotOldNames(oldNames, sequence, a);
    Object decodedStarlark = c.deserialize(in);
    if (!(decodedStarlark instanceof ImmutableMap<?, ?> starlark)) {
      throw failure("Expected recorded native Starlark map");
    }
    validateSnapshotMap(starlark, a, false);
    @SuppressWarnings("unchecked")
    ImmutableMap<String, String> checkedNames = (ImmutableMap<String, String>) oldNames;
    @SuppressWarnings("unchecked")
    ImmutableMap<Label, Object> checkedStarlark = (ImmutableMap<Label, Object>) starlark;
    return builder.build(checkedNames, checkedStarlark);
  }

  private SnapshotSequence newSnapshotSequence(Admission a) throws SerializationException {
    a.reserveObjects(1);
    a.reserveCollection(fragments.size(), 1, 32);
    return new SnapshotSequence();
  }

  private final class SnapshotSequence {
    final boolean[] represented = new boolean[fragments.size()];
    int currentClass = -1;
    int currentField = -1;

    Field accept(int classId, int fieldId) throws SerializationException {
      if (classId < 0 || classId >= fragments.size() || classId < currentClass) {
        throw failure("Unknown or unordered native snapshot class");
      }
      if (classId != currentClass) {
        finish();
        currentClass = classId;
        currentField = -1;
        represented[classId] = true;
      }
      int expected = nextVisible(currentClass, currentField + 1);
      if (fieldId != expected || fieldId >= fragments.get(classId).fields().size()) {
        throw failure("Missing, duplicated, internal or unordered native snapshot field");
      }
      currentField = fieldId;
      return fragments.get(classId).fields().get(fieldId);
    }

    void finish() throws SerializationException {
      if (currentClass >= 0
          && nextVisible(currentClass, currentField + 1)
              != fragments.get(currentClass).fields().size()) {
        throw failure("Incomplete native option snapshot class");
      }
    }
  }

  private int nextVisible(int classId, int start) {
    var fields = fragments.get(classId).fields();
    while (start < fields.size()) {
      boolean internal = false;
      for (var tag : fields.get(start).definition().getOptionMetadataTags()) {
        if (tag == OptionMetadataTag.INTERNAL) {
          internal = true;
          break;
        }
      }
      if (!internal) {
        break;
      }
      start++;
    }
    return start;
  }

  private void validateSnapshotOldNames(
      ImmutableMap<?, ?> aliases, SnapshotSequence sequence, Admission a)
      throws SerializationException {
    reserveCollection(a, aliases.size());
    int expected = 0;
    for (int classId = 0; classId < fragments.size(); classId++) {
      if (!sequence.represented[classId]) {
        continue;
      }
      var fields = fragments.get(classId).fields();
      for (int index = nextVisible(classId, 0);
          index < fields.size();
          index = nextVisible(classId, index + 1)) {
        var definition = fields.get(index).definition();
        String oldName = definition.getOldOptionName();
        if (!oldName.isEmpty()) {
          expected++;
          if (!definition.getOptionName().equals(aliases.get(oldName))) {
            throw failure("Native snapshot old-name mapping differs");
          }
        }
      }
    }
    if (aliases.size() != expected) {
      throw failure("Unknown native snapshot old-name mapping");
    }
  }

  private void validateSnapshotMap(ImmutableMap<?, ?> map, Admission a, boolean ordered)
      throws SerializationException {
    reserveCollection(a, map.size());
    Label previous = null;
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof Label label)) {
        throw failure("Expected native snapshot Starlark label key");
      }
      validateSnapshotField(LABEL, label, a);
      if (ordered && previous != null && previous.compareTo(label) >= 0) {
        throw failure("Native snapshot Starlark labels are not ordered");
      }
      validateSnapshotStarlark(entry.getValue(), a);
      previous = label;
    }
  }

  private record FragmentSchema(
      Class<? extends FragmentOptions> type,
      Class<?> implementation,
      ImmutableList<Field> fields) {}

  private static void requireSameFields(
      FragmentSchema schema, FragmentOptions stored, FragmentOptions normalized)
      throws SerializationException {
    for (Field field : schema.fields()) {
      if (!Objects.equals(
          field.definition().getValue(stored), field.definition().getValue(normalized))) {
        throw failure(
            "Noncanonical native option normalization: " + field.definition().getOptionName());
      }
    }
  }

  private record Shape(
      Class<?> type, @Nullable Shape first, @Nullable Shape second, ImmutableList<?> enumValues) {
    Shape(Class<?> type, @Nullable Shape first, @Nullable Shape second) {
      this(
          type,
          first,
          second,
          type.isEnum() ? ImmutableList.copyOf(type.getEnumConstants()) : ImmutableList.of());
    }

    String identity() {
      String enums =
          type.isEnum()
              ? enumValues.stream()
                  .map(value -> ((Enum<?>) value).name())
                  .reduce("", (left, right) -> left + ":" + right)
              : "";
      return type.getName()
          + enums
          + (type == TestShardingStrategy.class
              ? ":explicit=-1:disabled=-2:forced=nonnegative-int"
              : "")
          + (first == null
              ? ""
              : "<" + first.identity() + (second == null ? "" : "," + second.identity()) + ">");
    }
  }

  private static Shape shape(Type type, int depth) {
    if (depth > 8) {
      throw new IllegalArgumentException("Native option schema nesting exceeds limit");
    }
    if (type instanceof ParameterizedType parameterized) {
      Type raw = parameterized.getRawType();
      Type[] args = parameterized.getActualTypeArguments();
      if ((raw == List.class || raw == ImmutableList.class) && args.length == 1) {
        return new Shape(List.class, shape(args[0], depth + 1), null);
      }
      if ((raw == Map.class
              || raw == ImmutableMap.class
              || raw == Map.Entry.class
              || raw == Pair.class)
          && args.length == 2) {
        return new Shape((Class<?>) raw, shape(args[0], depth + 1), shape(args[1], depth + 1));
      }
    }
    if (type instanceof Class<?> cls
        && (cls == boolean.class
            || cls == Boolean.class
            || cls == int.class
            || cls == Integer.class
            || cls == long.class
            || cls == Long.class
            || cls == double.class
            || cls == Double.class
            || cls == String.class
            || cls == Void.class
            || cls == Label.class
            || cls == PathFragment.class
            || cls == Duration.class
            || cls.isEnum()
            || cls == RegexFilter.class
            || cls == PerLabelOptions.class
            || cls == RunUnder.class
            || cls == EnvVar.class
            || cls == ExecutionInfoModifier.class
            || cls == PlatformMappingKey.class
            || cls == TestShardingStrategy.class
            || cls == DottedVersion.Option.class)) {
      return new Shape(cls, null, null);
    }
    throw new IllegalArgumentException("Unsupported native option schema type: " + type);
  }

  private void writeValue(
      SerializationContext context,
      CodedOutputStream out,
      Shape shape,
      @Nullable Object value,
      Admission a)
      throws SerializationException, IOException {
    if (!snapshotValues) {
      writeValueInline(context, out, shape, value, a);
      return;
    }
    RawOptionValueState state = snapshotState(context);
    validateSnapshotField(shape, value, a);
    if (value == null || directSnapshotValue(shape, value)) {
      context.serialize(value, out);
      return;
    }
    Integer id = snapshotShapeIds.get(memoShape(shape));
    if (id == null) {
      throw failure("Unknown raw snapshot field schema");
    }
    context.serialize(state.value(value, id), out);
  }

  private void writeValueInline(
      SerializationContext context,
      CodedOutputStream out,
      Shape shape,
      @Nullable Object value,
      Admission a)
      throws SerializationException, IOException {
    a.enterValue();
    try {
      if (value == null) {
        if (shape.type().isPrimitive()) {
          throw failure("Null primitive native option");
        }
        out.writeBoolNoTag(false);
        return;
      }
      out.writeBoolNoTag(true);
      Class<?> type = shape.type();
      if (type == boolean.class || type == Boolean.class) {
        requireClass(value, Boolean.class);
        out.writeBoolNoTag((Boolean) value);
        if (snapshotValues) {
          out.writeBoolNoTag(value == Boolean.valueOf((Boolean) value));
        }
      } else if (type == int.class || type == Integer.class) {
        requireClass(value, Integer.class);
        out.writeSInt32NoTag((Integer) value);
        if (snapshotValues) {
          a.reserveObjects(1);
          a.reserveBytes(24);
          out.writeBoolNoTag(value == Integer.valueOf((Integer) value));
        }
      } else if (type == long.class || type == Long.class) {
        requireClass(value, Long.class);
        out.writeSInt64NoTag((Long) value);
        if (snapshotValues) {
          a.reserveObjects(1);
          a.reserveBytes(24);
          out.writeBoolNoTag(value == Long.valueOf((Long) value));
        }
      } else if (type == double.class || type == Double.class) {
        requireClass(value, Double.class);
        out.writeFixed64NoTag(Double.doubleToRawLongBits((Double) value));
      } else if (type == String.class) {
        requireClass(value, String.class);
        writeText(out, (String) value, a);
      } else if (type.isEnum()) {
        if (!(value instanceof Enum<?> e) || e.getDeclaringClass() != type) {
          throw failure("Native option enum type differs");
        }
        out.writeUInt32NoTag(e.ordinal());
      } else if (type == Label.class) {
        requireClass(value, Label.class);
        Label label = (Label) value;
        if (!label.getRepository().isVisible()) {
          throw failure("Nonvisible native option label is unsupported");
        }
        writeText(out, label.getCanonicalForm(), a);
      } else if (type == PathFragment.class) {
        if (!(value instanceof PathFragment path)) {
          throw failure("Expected native option path");
        }
        context.serialize(path, out);
      } else if (type == List.class) {
        if (!(value instanceof List<?> list)) {
          throw failure("Expected native option list");
        }
        if (memoizeConfigurationCollections && sharedListShape(shape)) {
          boolean shared = list instanceof ImmutableList<?>;
          out.writeBoolNoTag(shared);
          if (shared) {
            validateSharedList(shape, list, a);
            context.serialize(list, out);
            return;
          }
        }
        if (snapshotValues) {
          out.writeUInt32NoTag(snapshotListKind(list));
        }
        reserveCollection(a, list.size());
        out.writeUInt32NoTag(list.size());
        for (Object item : list) {
          if (item == null) {
            throw failure("Null native option list element");
          }
          writeValue(context, out, shape.first(), item, a);
        }
      } else if (type == Map.class || type == ImmutableMap.class) {
        if (!(value instanceof Map<?, ?> map)) {
          throw failure("Expected native option map");
        }
        if (memoizeConfigurationCollections && sharedMapShape(shape)) {
          boolean shared = map instanceof ImmutableMap<?, ?>;
          out.writeBoolNoTag(shared);
          if (shared) {
            validateSharedMap(shape, map, a);
            context.serialize(map, out);
            return;
          }
        }
        if (snapshotValues) {
          out.writeUInt32NoTag(snapshotMapKind(map));
        }
        reserveCollection(a, map.size());
        out.writeUInt32NoTag(map.size());
        for (var entry : map.entrySet()) {
          if (type == ImmutableMap.class && (entry.getKey() == null || entry.getValue() == null)) {
            throw failure("Null immutable native option map entry");
          }
          writeValue(context, out, shape.first(), entry.getKey(), a);
          writeValue(context, out, shape.second(), entry.getValue(), a);
        }
      } else if (type == Map.Entry.class) {
        if (!(value instanceof Map.Entry<?, ?> entry)) {
          throw failure("Expected native option entry");
        }
        if (snapshotValues) {
          out.writeUInt32NoTag(snapshotEntryKind(entry));
        }
        writeValue(context, out, shape.first(), entry.getKey(), a);
        writeValue(context, out, shape.second(), entry.getValue(), a);
      } else if (type == Pair.class) {
        requireClass(value, Pair.class);
        writeValue(context, out, shape.first(), ((Pair<?, ?>) value).first, a);
        writeValue(context, out, shape.second(), ((Pair<?, ?>) value).second, a);
      } else if (type == Duration.class) {
        requireClass(value, Duration.class);
        out.writeSInt64NoTag(((Duration) value).getSeconds());
        out.writeUInt32NoTag(((Duration) value).getNano());
      } else if (type == TestShardingStrategy.class) {
        if (!(value instanceof TestShardingStrategy strategy)) {
          throw failure("Expected native test sharding strategy");
        }
        // Validate before dispatch so an arbitrary implementation cannot select another codec.
        TestShardingStrategy.serializationCode(strategy);
        context.serialize(strategy, out);
      } else if (type == EnvVar.class) {
        switch (value) {
          case EnvVar.Set set -> {
            out.writeUInt32NoTag(1);
            writeOptionText(context, out, set.name(), a);
            writeOptionText(context, out, set.value(), a);
          }
          case EnvVar.Inherit inherit -> {
            out.writeUInt32NoTag(2);
            writeOptionText(context, out, inherit.name(), a);
          }
          case EnvVar.Unset unset -> {
            out.writeUInt32NoTag(3);
            writeOptionText(context, out, unset.name(), a);
          }
          default -> throw failure("Unknown environment option shape");
        }
      } else if (type == RegexFilter.class) {
        requireClass(value, RegexFilter.class);
        context.serialize(value, out);
      } else if (type == PerLabelOptions.class) {
        requireClass(value, PerLabelOptions.class);
        writeValue(context, out, REGEX, ((PerLabelOptions) value).getRegexFilter(), a);
        writeValue(context, out, STRINGS, ((PerLabelOptions) value).getOptions(), a);
      } else if (type == RunUnder.class) {
        switch (value) {
          case RunUnder.LabelRunUnder run -> {
            out.writeUInt32NoTag(1);
            writeOptionText(context, out, run.value(), a);
            writeValue(context, out, STRINGS, run.options(), a);
            writeValue(context, out, LABEL, run.label(), a);
          }
          case RunUnder.CommandRunUnder run -> {
            out.writeUInt32NoTag(2);
            writeOptionText(context, out, run.value(), a);
            writeValue(context, out, STRINGS, run.options(), a);
            writeOptionText(context, out, run.command(), a);
          }
          default -> throw failure("Unknown run-under option shape");
        }
      } else if (type == ExecutionInfoModifier.class) {
        if (!(value instanceof ExecutionInfoModifier modifier)) {
          throw failure("Expected execution-info modifier");
        }
        String input = new ExecutionInfoModifier.Converter().reverseForStarlark(modifier);
        checkModifier(input, a);
        try {
          if (!new ExecutionInfoModifier.Converter().convert(input).equals(modifier)) {
            throw failure("Unsupported execution-info modifier shape");
          }
        } catch (OptionsParsingException e) {
          throw new SerializationException(e);
        }
        writeOptionText(context, out, input, a);
      } else if (type == PlatformMappingKey.class) {
        requireClass(value, PlatformMappingKey.class);
        PlatformMappingKey key = (PlatformMappingKey) value;
        boolean explicit = !key.equals(PlatformMappingKey.DEFAULT);
        if (explicit
            && !key.equals(
                PlatformMappingKey.createExplicitlySet(key.getWorkspaceRelativeMappingPath()))) {
          throw failure("Unsupported platform mapping provenance");
        }
        out.writeBoolNoTag(explicit);
        if (snapshotValues) {
          writeValue(context, out, PATH, key.getWorkspaceRelativeMappingPath(), a);
        } else {
          writeText(out, key.getWorkspaceRelativeMappingPath().getPathString(), a);
        }
      } else if (type == DottedVersion.Option.class) {
        requireClass(value, DottedVersion.Option.class);
        context.serialize(value, out);
      } else if (snapshotValues && type == StarlarkInt.class) {
        writeStarlarkInline(context, out, value, a);
      } else if (snapshotValues && type == StarlarkSet.class) {
        StarlarkSet<?> set = (StarlarkSet<?>) value;
        reserveCollection(a, set.size());
        out.writeUInt32NoTag(set.size());
        for (Object element : set) {
          writeValue(context, out, STRING, element, a);
        }
      } else {
        throw failure("Unsupported native option value shape: " + type.getName());
      }
    } finally {
      a.exitValue();
    }
  }

  @Nullable
  private Object readValue(
      DeserializationContext context, CodedInputStream in, Shape shape, Admission a)
      throws SerializationException, IOException {
    if (!snapshotValues) {
      return readValueInline(context, in, shape, a);
    }
    snapshotState(context);
    Object decoded = context.deserialize(in);
    if (decoded instanceof RawOptionValueState.Value holder) {
      checkSnapshotHolder(holder, context);
      if (!snapshotShapes.get(holder.shape).equals(memoShape(shape))) {
        throw failure("Raw snapshot memo field schema differs");
      }
      decoded = holder.raw;
    }
    validateSnapshotField(shape, decoded, a);
    return decoded;
  }

  @Nullable
  private Object readValueInline(
      DeserializationContext context, CodedInputStream in, Shape shape, Admission a)
      throws SerializationException, IOException {
    a.enterValue();
    try {
      if (!readBoolean(in)) {
        if (shape.type().isPrimitive()) {
          throw failure("Null primitive native option");
        }
        return null;
      }
      Class<?> type = shape.type();
      if (type == boolean.class || type == Boolean.class) {
        boolean value = readBoolean(in);
        if (snapshotValues) {
          return restoreBoolean(value, readBoolean(in), a);
        }
        return value;
      }
      if (type == int.class || type == Integer.class) {
        int value = in.readSInt32();
        if (snapshotValues) {
          return restoreInteger(value, readBoolean(in), a);
        }
        return value;
      }
      if (type == long.class || type == Long.class) {
        long value = in.readSInt64();
        if (snapshotValues) {
          return restoreLong(value, readBoolean(in), a);
        }
        return value;
      }
      if (type == double.class || type == Double.class) {
        return Double.longBitsToDouble(in.readFixed64());
      }
      if (type == String.class) {
        return readText(in, a);
      }
      if (type.isEnum()) {
        int index = in.readUInt32();
        if (index < 0 || index >= shape.enumValues().size()) {
          throw failure("Invalid native option enum");
        }
        return shape.enumValues().get(index);
      }
      if (type == Label.class) {
        String text = readText(in, a);
        a.reserveObjects(3);
        try {
          Label label = Label.parseCanonical(text);
          if (!label.getRepository().isVisible() || !text.equals(label.getCanonicalForm())) {
            throw failure("Noncanonical native option label");
          }
          return label;
        } catch (LabelSyntaxException e) {
          throw new SerializationException("Invalid option label", e);
        }
      }
      if (type == PathFragment.class) {
        Object value = context.deserialize(in);
        if (!(value instanceof PathFragment path)) {
          throw failure("Expected native option path memo value");
        }
        return path;
      }
      if (type == List.class) {
        if (memoizeConfigurationCollections && sharedListShape(shape) && readBoolean(in)) {
          Object value = context.deserialize(in);
          if (!(value instanceof ImmutableList<?> list)) {
            throw failure("Expected shared immutable native option list");
          }
          validateSharedList(shape, list, a);
          return list;
        }
        int kind = snapshotValues ? in.readUInt32() : 0;
        if (kind < 0 || kind > 7) {
          throw failure("Unknown raw native option list kind");
        }
        int count = readCount(in, a);
        if ((kind == 6 && count != 1) || (kind == 7 && count != 0)) {
          throw failure("Native singleton/empty list cardinality differs");
        }
        a.reserveObjects(1);
        var list = ImmutableList.builderWithExpectedSize(count);
        for (int i = 0; i < count; i++) {
          Object item = readValue(context, in, shape.first(), a);
          if (item == null) {
            throw failure("Null native option list element");
          }
          list.add(item);
        }
        ImmutableList<Object> values = list.build();
        if (!snapshotValues || kind == 0) {
          return values;
        }
        a.reserveCollection(count, 8, 32);
        return switch (kind) {
          case 1 -> new ArrayList<>(values);
          case 2 -> Arrays.asList(values.toArray());
          case 3 -> List.copyOf(values);
          case 4 -> StarlarkList.immutableCopyOf(values);
          case 5 -> Tuple.copyOf(values);
          case 6 -> Collections.singletonList(values.getFirst());
          case 7 -> Collections.emptyList();
          default -> throw failure("Unknown raw native option list kind");
        };
      }
      if (type == Map.class || type == ImmutableMap.class) {
        if (memoizeConfigurationCollections && sharedMapShape(shape) && readBoolean(in)) {
          Object value = context.deserialize(in);
          if (!(value instanceof ImmutableMap<?, ?> map)) {
            throw failure("Expected shared immutable native option map");
          }
          validateSharedMap(shape, map, a);
          return map;
        }
        int kind = snapshotValues ? in.readUInt32() : -1;
        if (snapshotValues && (kind < 0 || kind > 3)) {
          throw failure("Unknown raw native option map kind");
        }
        int count = readCount(in, a);
        a.reserveObjects(count + 2);
        Map<Object, Object> map;
        if (kind == 2) {
          if (!shape.first().type().isEnum()) {
            throw failure("Raw native EnumMap requires a finite enum key schema");
          }
          a.reserveCollection(shape.first().enumValues().size(), 8, 32);
          map = newEnumMap(shape.first().type());
        } else {
          if (snapshotValues) {
            a.reserveCollection(count, 48, 64);
          }
          map = new LinkedHashMap<>();
        }
        for (int i = 0; i < count; i++) {
          Object key = readValue(context, in, shape.first(), a);
          Object value = readValue(context, in, shape.second(), a);
          if (map.containsKey(key)) {
            throw failure("Duplicate native option map key");
          }
          if (type == ImmutableMap.class && (key == null || value == null)) {
            throw failure("Null immutable native option map entry");
          }
          map.put(key, value);
        }
        // Java's default bytecode_optimizers map deliberately contains a null Label value.
        if (snapshotValues) {
          return switch (kind) {
            case 0 -> ImmutableMap.copyOf(map);
            case 1, 2 -> map;
            case 3 -> Collections.unmodifiableMap(map);
            default -> throw failure("Unknown raw native option map kind");
          };
        }
        return type == ImmutableMap.class
            ? ImmutableMap.copyOf(map)
            : Collections.unmodifiableMap(map);
      }
      if (type == Map.Entry.class) {
        int kind = snapshotValues ? in.readUInt32() : 1;
        if (kind < 0 || kind > 2) {
          throw failure("Unknown raw native option entry kind");
        }
        Object key = readValue(context, in, shape.first(), a);
        Object value = readValue(context, in, shape.second(), a);
        return switch (kind) {
          case 0 -> Maps.immutableEntry(key, value);
          case 1 -> new AbstractMap.SimpleImmutableEntry<>(key, value);
          case 2 -> new AbstractMap.SimpleEntry<>(key, value);
          default -> throw failure("Unknown raw native option entry kind");
        };
      }
      if (type == Pair.class) {
        return Pair.of(
            readValue(context, in, shape.first(), a), readValue(context, in, shape.second(), a));
      }
      if (type == Duration.class) {
        long seconds = in.readSInt64();
        int nanos = in.readUInt32();
        if (nanos < 0 || nanos > 999999999) {
          throw failure("Noncanonical duration nanos");
        }
        return Duration.ofSeconds(seconds, nanos);
      }
      if (type == TestShardingStrategy.class) {
        Object value = context.deserialize(in);
        if (!(value instanceof TestShardingStrategy strategy)) {
          throw failure("Expected native test sharding strategy memo value");
        }
        TestShardingStrategy.serializationCode(strategy);
        return strategy;
      }
      if (type == EnvVar.class) {
        int tag = in.readUInt32();
        String name = readOptionText(context, in, a);
        return switch (tag) {
          case 1 -> new EnvVar.Set(name, readOptionText(context, in, a));
          case 2 -> new EnvVar.Inherit(name);
          case 3 -> new EnvVar.Unset(name);
          default -> throw failure("Unknown environment option tag");
        };
      }
      if (type == RegexFilter.class) {
        Object value = context.deserialize(in);
        if (!(value instanceof RegexFilter filter)) {
          throw failure("Expected native option regex memo value");
        }
        return filter;
      }
      if (type == PerLabelOptions.class) {
        var filter = (RegexFilter) readValue(context, in, REGEX, a);
        Object decodedOptions = readValue(context, in, STRINGS, a);
        @SuppressWarnings("unchecked")
        List<String> options =
            snapshotValues ? (List<String>) decodedOptions : stringList(decodedOptions);
        if (filter == null) {
          throw failure("Null per-label option filter");
        }
        return new PerLabelOptions(filter, options);
      }
      if (type == RunUnder.class) {
        int tag = in.readUInt32();
        String value = readOptionText(context, in, a);
        ImmutableList<String> options = stringList(readValue(context, in, STRINGS, a));
        if (tag == 1) {
          Label label = (Label) readValue(context, in, LABEL, a);
          if (label == null) {
            throw failure("Null run-under label");
          }
          return new RunUnder.LabelRunUnder(value, options, label);
        }
        if (tag == 2) {
          return new RunUnder.CommandRunUnder(value, options, readOptionText(context, in, a));
        }
        throw failure("Unknown run-under option tag");
      }
      if (type == ExecutionInfoModifier.class) {
        String text = readOptionText(context, in, a);
        checkModifier(text, a);
        try {
          return new ExecutionInfoModifier.Converter().convert(text);
        } catch (OptionsParsingException e) {
          throw new SerializationException("Invalid execution-info modifier", e);
        }
      }
      if (type == PlatformMappingKey.class) {
        boolean explicit = readBoolean(in);
        PathFragment path =
            snapshotValues ? (PathFragment) readValue(context, in, PATH, a) : readPath(in, a);
        if (path == null) {
          throw failure("Null raw platform mapping path");
        }
        if (!explicit
            && !path.equals(PlatformMappingKey.DEFAULT.getWorkspaceRelativeMappingPath())) {
          throw failure("Noncanonical default platform mapping path");
        }
        PlatformMappingKey result =
            explicit ? PlatformMappingKey.createExplicitlySet(path) : PlatformMappingKey.DEFAULT;
        if (snapshotValues && result.getWorkspaceRelativeMappingPath() != path) {
          throw failure("Native platform mapping interner replaced the recorded path occurrence");
        }
        return result;
      }
      if (type == DottedVersion.Option.class) {
        Object value = context.deserialize(in);
        if (!(value instanceof DottedVersion.Option option)) {
          throw failure("Expected native dotted version option memo value");
        }
        return option;
      }
      if (snapshotValues && type == StarlarkInt.class) {
        Object value = readStarlarkInline(context, in, a);
        if (!(value instanceof StarlarkInt)) {
          throw failure("Expected raw Starlark integer payload");
        }
        return value;
      }
      if (snapshotValues && type == StarlarkSet.class) {
        int size = readCount(in, a);
        a.reserveCollection(size, 40, 96);
        var elements = ImmutableSet.builderWithExpectedSize(size);
        for (int i = 0; i < size; i++) {
          Object item = readValue(context, in, STRING, a);
          if (item == null) {
            throw failure("Null raw Starlark string-set element");
          }
          elements.add(item);
        }
        var built = elements.build();
        if (built.size() != size) {
          throw failure("Duplicate raw Starlark string-set element");
        }
        return StarlarkSet.immutableCopyOf(built);
      }
      throw failure("Unsupported nonnull native option type: " + type.getName());
    } finally {
      a.exitValue();
    }
  }

  private static boolean directSnapshotValue(Shape shape, Object value) {
    Class<?> type = shape.type();
    return type == String.class
        || type == Label.class
        || type == PathFragment.class
        || type == RegexFilter.class
        || type == DottedVersion.Option.class
        || type == TestShardingStrategy.class
        || type == Duration.class
        || type == double.class
        || type == Double.class
        || type == TestTimeout.class
        || type == TestSize.class
        || value instanceof ImmutableMap<?, ?>
        || (value instanceof ImmutableList<?> list && (list.isEmpty() || sharedListShape(shape)));
  }

  // Fresh wrappers are intentional: valueOf would merge distinct recorded occurrences in its
  // cache range. The marker separately preserves references to the native cached singleton.
  @SuppressWarnings({"removal", "BoxedPrimitiveConstructor"})
  private static Boolean restoreBoolean(boolean value, boolean canonical, Admission a)
      throws SerializationException {
    if (canonical) {
      return Boolean.valueOf(value);
    }
    a.reserveObjects(1);
    a.reserveBytes(24);
    return new Boolean(value);
  }

  @SuppressWarnings({"removal", "BoxedPrimitiveConstructor", "BoxedPrimitiveEquality"})
  private static Integer restoreInteger(int value, boolean canonical, Admission a)
      throws SerializationException {
    a.reserveObjects(canonical ? 2 : 1);
    a.reserveBytes(canonical ? 48 : 24);
    if (!canonical) {
      return new Integer(value);
    }
    Integer result = Integer.valueOf(value);
    if (result != Integer.valueOf(value)) {
      throw failure("Noncanonical cached raw integer marker");
    }
    return result;
  }

  @SuppressWarnings({"removal", "BoxedPrimitiveConstructor", "BoxedPrimitiveEquality"})
  private static Long restoreLong(long value, boolean canonical, Admission a)
      throws SerializationException {
    a.reserveObjects(canonical ? 2 : 1);
    a.reserveBytes(canonical ? 48 : 24);
    if (!canonical) {
      return new Long(value);
    }
    Long result = Long.valueOf(value);
    if (result != Long.valueOf(value)) {
      throw failure("Noncanonical cached raw long marker");
    }
    return result;
  }

  /** Typed checks also run when the enclosing memo returns a previously decoded occurrence. */
  private void validateSnapshotField(Shape shape, @Nullable Object value, Admission a)
      throws SerializationException {
    a.enterValue();
    try {
      if (value == null) {
        if (shape.type().isPrimitive()) {
          throw failure("Null primitive snapshot field");
        }
        return;
      }
      Class<?> type = memoShape(shape).type();
      if (type == List.class) {
        if (!(value instanceof List<?> list)) {
          throw failure("Expected raw native option list");
        }
        snapshotListKind(list);
        reserveCollection(a, list.size());
        for (Object item : list) {
          if (item == null) {
            throw failure("Null raw native option list element");
          }
          validateSnapshotField(shape.first(), item, a);
        }
      } else if (type == Map.class || type == ImmutableMap.class) {
        if (!(value instanceof Map<?, ?> map)
            || (type == ImmutableMap.class && !(value instanceof ImmutableMap<?, ?>))) {
          throw failure("Expected raw native option map");
        }
        snapshotMapKind(map);
        reserveCollection(a, map.size());
        for (var entry : map.entrySet()) {
          validateSnapshotField(shape.first(), entry.getKey(), a);
          validateSnapshotField(shape.second(), entry.getValue(), a);
        }
      } else if (type == Map.Entry.class) {
        if (!(value instanceof Map.Entry<?, ?> entry)) {
          throw failure("Expected raw native option entry");
        }
        snapshotEntryKind(entry);
        validateSnapshotField(shape.first(), entry.getKey(), a);
        validateSnapshotField(shape.second(), entry.getValue(), a);
      } else if (type == Pair.class) {
        requireClass(value, Pair.class);
        validateSnapshotField(shape.first(), ((Pair<?, ?>) value).first, a);
        validateSnapshotField(shape.second(), ((Pair<?, ?>) value).second, a);
      } else if (type.isEnum()) {
        if (!(value instanceof Enum<?> enumeration) || enumeration.getDeclaringClass() != type) {
          throw failure("Raw native option enum type differs");
        }
      } else if (type == String.class) {
        requireClass(value, String.class);
        validateMemoText((String) value);
      } else if (type == Label.class) {
        requireClass(value, Label.class);
        Label label = (Label) value;
        if (!label.getRepository().isVisible()) {
          throw failure("Nonvisible raw native option label");
        }
        long bytes =
            3L
                + (label.getRepository().isMain() ? 0 : 2)
                + validateMemoText(label.getRepository().getName())
                + validateMemoText(label.getPackageName())
                + validateMemoText(label.getName());
        if (bytes > maximumTextBytes) {
          throw failure("Raw native option label exceeds text limit");
        }
      } else if (type == PathFragment.class) {
        if (!(value instanceof PathFragment)) {
          throw failure("Expected raw native option path");
        }
      } else if (type == EnvVar.class) {
        if (!(value instanceof EnvVar.Set
            || value instanceof EnvVar.Inherit
            || value instanceof EnvVar.Unset)) {
          throw failure("Unknown raw environment option shape");
        }
      } else if (type == RunUnder.class) {
        if (!(value instanceof RunUnder.LabelRunUnder
            || value instanceof RunUnder.CommandRunUnder)) {
          throw failure("Unknown raw run-under option shape");
        }
      } else if (type == TestShardingStrategy.class) {
        if (!(value instanceof TestShardingStrategy strategy)) {
          throw failure("Expected raw native test sharding strategy");
        }
        TestShardingStrategy.serializationCode(strategy);
      } else if (type == ExecutionInfoModifier.class) {
        if (value.getClass() != NATIVE_MODIFIER_CLASS) {
          throw failure("Unknown raw execution-info modifier implementation");
        }
      } else if (type == StarlarkInt.class) {
        if (!(value instanceof StarlarkInt)) {
          throw failure("Expected raw Starlark integer");
        }
      } else if (type == StarlarkSet.class) {
        if (!(value instanceof StarlarkSet<?> set) || !set.isImmutable()) {
          throw failure("Expected immutable raw Starlark set");
        }
        validateStringSet(set, a);
      } else {
        requireClass(value, type);
      }
    } finally {
      a.exitValue();
    }
  }

  private static boolean sharedMapShape(Shape shape) {
    if (shape.type() != Map.class && shape.type() != ImmutableMap.class) {
      return false;
    }
    return (shape.first().type() == TestTimeout.class && shape.second().type() == Duration.class)
        || (shape.first().type() == String.class && shape.second().type() == Double.class)
        || (shape.first().type() == TestSize.class
            && shape.second().type() == ImmutableMap.class
            && shape.second().first().type() == String.class
            && shape.second().second().type() == Double.class);
  }

  private static boolean sharedListShape(Shape shape) {
    return shape.type() == List.class
        && (shape.first().type() == String.class || shape.first().type() == Label.class);
  }

  /** Checks the declared element type even when a memo alias bypasses the collection codec. */
  private void validateSharedList(Shape shape, List<?> list, Admission admission)
      throws SerializationException {
    reserveCollection(admission, list.size());
    for (Object item : list) {
      if (shape.first().type() == String.class) {
        if (!(item instanceof String text)) {
          throw failure("Expected nonnull native option string-list element");
        }
        validateMemoText(text);
      } else {
        if (!(item instanceof Label label) || !label.getRepository().isVisible()) {
          throw failure("Expected nonnull visible native option label-list element");
        }
        // Check the entire canonical spelling without allocating a concatenated string.
        long bytes =
            3L
                + (label.getRepository().isMain() ? 0 : 2)
                + validateMemoText(label.getRepository().getName())
                + validateMemoText(label.getPackageName())
                + validateMemoText(label.getName());
        if (bytes > maximumTextBytes) {
          throw failure("Native option label exceeds limit");
        }
      }
    }
  }

  /** Checks typed fields even when a memo backreference bypasses the shared map codec body. */
  private void validateSharedMap(Shape shape, Map<?, ?> map, Admission admission)
      throws SerializationException {
    admission.enterValue();
    try {
      reserveCollection(admission, map.size());
      Class<?> keyType = shape.first().type();
      if ((keyType == TestTimeout.class || keyType == TestSize.class) && map.size() > 4) {
        throw failure("Too many native test map enum keys");
      }
      for (var entry : map.entrySet()) {
        Object key = entry.getKey();
        Object value = entry.getValue();
        if (keyType == String.class) {
          requireClass(key, String.class);
          validateMemoText((String) key);
          requireClass(value, Double.class);
        } else if (keyType == TestTimeout.class) {
          requireClass(key, TestTimeout.class);
          requireClass(value, Duration.class);
        } else if (keyType == TestSize.class) {
          requireClass(key, TestSize.class);
          if (!(value instanceof ImmutableMap<?, ?> nested)) {
            throw failure("Expected immutable native test resource map");
          }
          validateSharedMap(shape.second(), nested, admission);
        } else {
          throw failure("Unsupported shared native option map shape");
        }
      }
    } finally {
      admission.exitValue();
    }
  }

  /** UTF-8 length and scalar validation without allocating an encoded copy during alias checks. */
  private int validateMemoText(String text) throws SerializationException {
    int bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x80) {
        bytes++;
      } else if (c < 0x800) {
        bytes += 2;
      } else if (Character.isHighSurrogate(c)) {
        if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) {
          throw failure("Malformed native option text");
        }
        bytes += 4;
      } else if (Character.isLowSurrogate(c)) {
        throw failure("Malformed native option text");
      } else {
        bytes += 3;
      }
      if (bytes > maximumTextBytes) {
        throw failure("Native option text exceeds limit");
      }
    }
    return bytes;
  }

  private void writeStarlark(
      SerializationContext context, CodedOutputStream out, Object value, Admission a)
      throws SerializationException, IOException {
    if (snapshotValues) {
      writeSnapshotStarlark(context, value, out);
      return;
    }
    writeStarlarkInline(context, out, value, a);
  }

  /**
   * Shares native setting values with current options, recorded defaults and on-leave snapshots.
   */
  public void writeSnapshotStarlark(
      SerializationContext context, Object value, CodedOutputStream out)
      throws SerializationException, IOException {
    snapshotState(context);
    Admission a = requireAdmission(context);
    if (value instanceof ImmutableSet<?> set) {
      validateStringSet(set, a);
      context.serialize(set, out);
    } else {
      writeValue(context, out, snapshotStarlarkShape(value), value, a);
    }
  }

  public Object readSnapshotStarlark(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    snapshotState(context);
    Object value = context.deserialize(in);
    if (value instanceof RawOptionValueState.Value holder) {
      checkSnapshotHolder(holder, context);
      value = holder.raw;
    }
    validateSnapshotStarlark(value, requireAdmission(context));
    return value;
  }

  private void checkSnapshotHolder(
      RawOptionValueState.Value holder, SerializationDependencyProvider context)
      throws SerializationException {
    if (holder.owner != snapshotState(context)
        || holder.shape < 0
        || holder.shape >= snapshotShapes.size()
        || holder.writing) {
      throw failure("Foreign or invalid raw option memo holder");
    }
  }

  private Shape snapshotStarlarkShape(Object value) throws SerializationException {
    if (value instanceof String) {
      return STRING;
    }
    if (value instanceof Label) {
      return LABEL;
    }
    if (value instanceof Boolean) {
      return BOOLEAN;
    }
    if (value instanceof Integer) {
      return INTEGER;
    }
    if (value instanceof StarlarkInt) {
      return STARLARK_INTEGER;
    }
    if (value instanceof StarlarkSet<?>) {
      return STARLARK_SET;
    }
    if (value instanceof List<?>) {
      return STRINGS;
    }
    throw failure("Unsupported raw Starlark setting value");
  }

  private void validateSnapshotStarlark(Object value, Admission a) throws SerializationException {
    if (value instanceof ImmutableSet<?> set) {
      validateStringSet(set, a);
    } else {
      validateSnapshotField(snapshotStarlarkShape(value), value, a);
    }
  }

  private void validateStringSet(Set<?> set, Admission a) throws SerializationException {
    reserveCollection(a, set.size());
    for (Object value : set) {
      if (!(value instanceof String text)) {
        throw failure("Expected raw Starlark string-set element");
      }
      validateMemoText(text);
    }
  }

  private void writeStarlarkInline(
      SerializationContext context, CodedOutputStream out, Object value, Admission a)
      throws SerializationException, IOException {
    a.enterValue();
    try {
      if (value instanceof Boolean bool) {
        out.writeUInt32NoTag(1);
        out.writeBoolNoTag(bool);
      } else if (value instanceof String text) {
        out.writeUInt32NoTag(2);
        writeText(out, text, a);
      } else if (value instanceof Integer number) {
        out.writeUInt32NoTag(3);
        out.writeSInt32NoTag(number);
      } else if (value instanceof StarlarkInt number) {
        a.reserveObjects(1);
        BigInteger integer = number.toBigInteger();
        if (integer.bitLength() > maximumTextBytes * 3L) {
          throw failure("Starlark integer exceeds text bound");
        }
        a.reserveBytes(2L * (integer.bitLength() / 3 + 2));
        out.writeUInt32NoTag(4);
        writeText(out, integer.toString(), a);
      } else if (value instanceof Label label) {
        out.writeUInt32NoTag(5);
        writeValue(context, out, LABEL, label, a);
      } else if (value instanceof List<?> list) {
        int tag = 6;
        if (value instanceof StarlarkList<?> starlarkList) {
          if (!starlarkList.isImmutable()) {
            throw failure("Mutable Starlark option list is unsupported");
          }
          tag = 7;
        } else if (value instanceof Tuple) {
          tag = 8;
        } else if (value instanceof Sequence<?> || !Starlark.type(value).equals("List")) {
          throw failure("Unknown Starlark option sequence shape");
        }
        out.writeUInt32NoTag(tag);
        reserveCollection(a, list.size());
        out.writeUInt32NoTag(list.size());
        for (Object item : list) {
          writeStarlark(context, out, item, a);
        }
      } else {
        throw failure("Unsupported Starlark build option value shape");
      }
    } finally {
      a.exitValue();
    }
  }

  private Object readStarlark(DeserializationContext context, CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    return snapshotValues ? readSnapshotStarlark(context, in) : readStarlarkInline(context, in, a);
  }

  private Object readStarlarkInline(
      DeserializationContext context, CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    a.enterValue();
    try {
      int tag = in.readUInt32();
      return switch (tag) {
        case 1 -> readBoolean(in);
        case 2 -> readText(in, a);
        case 3 -> in.readSInt32();
        case 4 -> {
          String text = readText(in, a);
          if (!text.matches("0|-?[1-9][0-9]*")) {
            throw failure("Noncanonical Starlark integer");
          }
          a.reserveBytes(text.length());
          yield StarlarkInt.of(new BigInteger(text));
        }
        case 5 -> {
          Object label = readValue(context, in, LABEL, a);
          if (label == null) {
            throw failure("Null Starlark label");
          }
          yield label;
        }
        case 6, 7, 8 -> {
          int count = readCount(in, a);
          a.reserveObjects(tag == 6 ? 1 : 2);
          var list = ImmutableList.builderWithExpectedSize(count);
          for (int i = 0; i < count; i++) {
            list.add(readStarlark(context, in, a));
          }
          ImmutableList<Object> values = list.build();
          yield switch (tag) {
            case 7 -> StarlarkList.immutableCopyOf(values);
            case 8 -> Tuple.copyOf(values);
            default -> values;
          };
        }
        default -> throw failure("Unknown Starlark build option value tag");
      };
    } finally {
      a.exitValue();
    }
  }

  private void writeOptionText(
      SerializationContext c, CodedOutputStream out, String text, Admission a)
      throws SerializationException, IOException {
    if (text == null) {
      throw failure("Null raw native option text");
    }
    if (snapshotValues) {
      writeValue(c, out, STRING, text, a);
    } else {
      writeText(out, text, a);
    }
  }

  private String readOptionText(DeserializationContext c, CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    if (!snapshotValues) {
      return readText(in, a);
    }
    Object value = readValue(c, in, STRING, a);
    if (!(value instanceof String text)) {
      throw failure("Null raw native option text");
    }
    return text;
  }

  private void writeText(CodedOutputStream out, String text, Admission a)
      throws SerializationException, IOException {
    // Count and validate before emitting any text; write directly to the bounded context buffer.
    // No CharsetEncoder or intermediate UTF-8 array can expand outside that buffer's admission.
    if (text == null || text.length() > maximumTextBytes) {
      throw failure("Null or oversized native option text");
    }
    int bytes = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) {
          throw failure("Invalid native option Unicode surrogate");
        }
        bytes += 4;
      } else if (Character.isLowSurrogate(c)) {
        throw failure("Invalid native option Unicode surrogate");
      } else {
        bytes += c < 128 ? 1 : c < 2048 ? 2 : 3;
      }
      if (bytes > maximumTextBytes) {
        throw failure("Native option UTF-8 exceeds limit");
      }
    }
    out.writeUInt32NoTag(bytes);
    for (int i = 0; i < text.length(); i++) {
      int c = text.charAt(i);
      if (c < 128) {
        out.writeRawByte((byte) c);
      } else if (c < 2048) {
        out.writeRawByte((byte) (192 | (c >>> 6)));
        out.writeRawByte((byte) (128 | (c & 63)));
      } else if (Character.isHighSurrogate((char) c)) {
        c = Character.toCodePoint((char) c, text.charAt(++i));
        out.writeRawByte((byte) (240 | (c >>> 18)));
        out.writeRawByte((byte) (128 | ((c >>> 12) & 63)));
        out.writeRawByte((byte) (128 | ((c >>> 6) & 63)));
        out.writeRawByte((byte) (128 | (c & 63)));
      } else {
        out.writeRawByte((byte) (224 | (c >>> 12)));
        out.writeRawByte((byte) (128 | ((c >>> 6) & 63)));
        out.writeRawByte((byte) (128 | (c & 63)));
      }
    }
  }

  private String readText(CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    int length = in.readUInt32();
    if (length < 0 || length > maximumTextBytes) {
      throw failure("Native option text length exceeds limit");
    }
    requireAvailable(in, length);
    a.reserveObjects(3);
    a.reserveBytes(5L * length + 32);
    byte[] bytes = in.readRawBytes(length);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new SerializationException("Malformed native option UTF-8", e);
    }
  }

  private PathFragment readPath(CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    String text = readText(in, a);
    PathFragment path = PathFragment.create(text);
    if (!path.getPathString().equals(text)) {
      throw failure("Noncanonical native option path");
    }
    return path;
  }

  private static void checkPattern(@Nullable String pattern) throws SerializationException {
    if (pattern == null) {
      return;
    }
    if (pattern.length() > 2048) {
      throw failure("Native option regex exceeds audited syntax bound");
    }
    int openings = 0;
    boolean escaped = false;
    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (escaped) {
        escaped = false;
        continue;
      }
      if (c == '\\') {
        escaped = true;
        continue;
      }
      // Conservatively count every unescaped opener, including nested character classes and
      // delimiters inside quoted/comment syntax. Over-rejection is explicit; undercounting a
      // recursive Pattern parser construct could permit stack exhaustion before admission.
      if ((c == '(' || c == '[') && ++openings > 32) {
        throw failure("Native option regex structural delimiters exceed audited syntax bound");
      }
    }
  }

  private void checkModifier(String input, Admission a) throws SerializationException {
    checkPattern(input);
    int expressions = input.isEmpty() ? 0 : 1;
    for (int i = 0; i < input.length(); i++) {
      if (input.charAt(i) == ',') {
        expressions++;
      }
    }
    reserveCollection(a, expressions);
    a.reserveObjects(expressions * 3);
  }

  private int checkVersion(String text, Admission a) throws SerializationException {
    if (text.length() > maximumTextBytes) {
      throw failure("Dotted version exceeds text limit");
    }
    int components = 1;
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '.') {
        components++;
      }
    }
    reserveCollection(a, components);
    return components;
  }

  private int readCount(CodedInputStream in, Admission a)
      throws SerializationException, IOException {
    int count = in.readUInt32();
    // Each element consumes at least a presence/tag byte. Check before allocating a container.
    requireAvailable(in, count);
    reserveCollection(a, count);
    return count;
  }

  private void reserveCollection(Admission a, int count) throws SerializationException {
    if (count < 0 || count > maximumElements) {
      throw failure("Native option collection count exceeds limit");
    }
    a.reserveCollection(count, 16, 64);
  }

  private static void requireAvailable(CodedInputStream in, int length)
      throws SerializationException {
    int remaining = in.getBytesUntilLimit();
    if (length < 0 || remaining < 0 || length > remaining) {
      throw failure("Native options record length exceeds bounded input");
    }
  }

  private static boolean readBoolean(CodedInputStream in)
      throws IOException, SerializationException {
    int value = in.readRawByte() & 255;
    if (value > 1) {
      throw failure("Noncanonical native option boolean");
    }
    return value == 1;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableList<String> stringList(@Nullable Object value)
      throws SerializationException {
    if (!(value instanceof ImmutableList<?>)) {
      throw failure("Null string-list option");
    }
    return (ImmutableList<String>) value;
  }

  private static void requireClass(Object value, Class<?> type) throws SerializationException {
    if (value.getClass() != type) {
      throw failure("Unexpected option runtime type: " + value.getClass().getName());
    }
  }

  private static Admission requireAdmission(SerializationDependencyProvider context)
      throws SerializationException {
    try {
      return context.getDependency(Admission.class);
    } catch (NullPointerException e) {
      throw new SerializationException(
          "Strict native options require bounded serialization admission", e);
    }
  }

  private static SerializationException failure(String message) {
    return new SerializationException(message);
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void schemaText(MessageDigest digest, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
    digest.update(bytes);
  }
}
