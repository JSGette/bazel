// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.PatternSyntaxException;
import javax.annotation.Nullable;
import net.starlark.java.eval.Sequence;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkInt;
import net.starlark.java.eval.StarlarkList;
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
 * <p>The admission bounds typed-value visits, recursion, collection slots, and explicit allocation
 * requests. They are not a proof of total JVM heap usage: native option construction/normalization,
 * interners, and regex implementations still require separate ownership accounting.
 */
public final class NativeBuildOptionsCodec implements ObjectCodec<BuildOptions> {
  private static final int VERSION = 6;
  private static final int MAX_CLASSES = 64;
  private static final int MAX_FIELDS = 1024;
  private static final Shape STRING = new Shape(String.class, null, null);
  private static final Shape LABEL = new Shape(Label.class, null, null);
  private static final Shape STRINGS = new Shape(List.class, STRING, null);
  private static final Shape REGEX = new Shape(RegexFilter.class, null, null);
  private final ImmutableList<FragmentSchema> fragments;
  private final ImmutableMap<Class<? extends FragmentOptions>, Integer> fragmentIds;
  private final byte[] schemaDigest;
  private final int maximumTextBytes;
  private final int maximumElements;
  private final boolean memoizeConfigurationCollections;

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
    schemaText(digest, "strict-native-build-options-v6");
    schemaText(digest, "shared-configuration-collections=" + memoizeConfigurationCollections);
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
    schemaDigest = digest.digest();
  }

  public String formatId() {
    return "strict-native-build-options-v6:" + HexFormat.of().formatHex(schemaDigest);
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
    String checksum = readText(in, admission);
    if (!checksum.matches("[0-9a-f]{64}")) {
      throw failure("Malformed native options checksum");
    }
    BuildOptions result = builder.build();
    if (!result.checksum().equals(checksum)) {
      throw failure("Native options checksum mismatch after full reconstruction");
    }
    return result;
  }

  private record Field(OptionDefinition definition, Shape shape) {}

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
      } else if (type == int.class || type == Integer.class) {
        requireClass(value, Integer.class);
        out.writeSInt32NoTag((Integer) value);
      } else if (type == long.class || type == Long.class) {
        requireClass(value, Long.class);
        out.writeSInt64NoTag((Long) value);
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
            writeText(out, set.name(), a);
            writeText(out, set.value(), a);
          }
          case EnvVar.Inherit inherit -> {
            out.writeUInt32NoTag(2);
            writeText(out, inherit.name(), a);
          }
          case EnvVar.Unset unset -> {
            out.writeUInt32NoTag(3);
            writeText(out, unset.name(), a);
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
            writeText(out, run.value(), a);
            writeValue(context, out, STRINGS, run.options(), a);
            writeValue(context, out, LABEL, run.label(), a);
          }
          case RunUnder.CommandRunUnder run -> {
            out.writeUInt32NoTag(2);
            writeText(out, run.value(), a);
            writeValue(context, out, STRINGS, run.options(), a);
            writeText(out, run.command(), a);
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
        writeText(out, input, a);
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
        writeText(out, key.getWorkspaceRelativeMappingPath().getPathString(), a);
      } else if (type == DottedVersion.Option.class) {
        requireClass(value, DottedVersion.Option.class);
        context.serialize(value, out);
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
        return readBoolean(in);
      }
      if (type == int.class || type == Integer.class) {
        return in.readSInt32();
      }
      if (type == long.class || type == Long.class) {
        return in.readSInt64();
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
        int count = readCount(in, a);
        a.reserveObjects(1);
        var list = ImmutableList.builderWithExpectedSize(count);
        for (int i = 0; i < count; i++) {
          Object item = readValue(context, in, shape.first(), a);
          if (item == null) {
            throw failure("Null native option list element");
          }
          list.add(item);
        }
        return list.build();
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
        int count = readCount(in, a);
        a.reserveObjects(count + 2);
        var map = new LinkedHashMap<Object, Object>();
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
        return type == ImmutableMap.class
            ? ImmutableMap.copyOf(map)
            : Collections.unmodifiableMap(map);
      }
      if (type == Map.Entry.class) {
        return new AbstractMap.SimpleImmutableEntry<>(
            readValue(context, in, shape.first(), a), readValue(context, in, shape.second(), a));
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
        String name = readText(in, a);
        return switch (tag) {
          case 1 -> new EnvVar.Set(name, readText(in, a));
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
        var options = stringList(readValue(context, in, STRINGS, a));
        if (filter == null) {
          throw failure("Null per-label option filter");
        }
        return new PerLabelOptions(filter, options);
      }
      if (type == RunUnder.class) {
        int tag = in.readUInt32();
        String value = readText(in, a);
        ImmutableList<String> options = stringList(readValue(context, in, STRINGS, a));
        if (tag == 1) {
          Label label = (Label) readValue(context, in, LABEL, a);
          if (label == null) {
            throw failure("Null run-under label");
          }
          return new RunUnder.LabelRunUnder(value, options, label);
        }
        if (tag == 2) {
          return new RunUnder.CommandRunUnder(value, options, readText(in, a));
        }
        throw failure("Unknown run-under option tag");
      }
      if (type == ExecutionInfoModifier.class) {
        String text = readText(in, a);
        checkModifier(text, a);
        try {
          return new ExecutionInfoModifier.Converter().convert(text);
        } catch (OptionsParsingException e) {
          throw new SerializationException("Invalid execution-info modifier", e);
        }
      }
      if (type == PlatformMappingKey.class) {
        boolean explicit = readBoolean(in);
        PathFragment path = readPath(in, a);
        if (!explicit
            && !path.equals(PlatformMappingKey.DEFAULT.getWorkspaceRelativeMappingPath())) {
          throw failure("Noncanonical default platform mapping path");
        }
        return explicit ? PlatformMappingKey.createExplicitlySet(path) : PlatformMappingKey.DEFAULT;
      }
      if (type == DottedVersion.Option.class) {
        Object value = context.deserialize(in);
        if (!(value instanceof DottedVersion.Option option)) {
          throw failure("Expected native dotted version option memo value");
        }
        return option;
      }
      throw failure("Unsupported nonnull native option type: " + type.getName());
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
