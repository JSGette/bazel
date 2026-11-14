// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.readBoolean;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.typed;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.devtools.build.lib.actions.ActionEnvironment;
import com.google.devtools.build.lib.actions.BuildConfigurationEvent;
import com.google.devtools.build.lib.actions.CommandLineLimits;
import com.google.devtools.build.lib.analysis.PlatformConfiguration;
import com.google.devtools.build.lib.analysis.ShellConfiguration;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.SerializationData;
import com.google.devtools.build.lib.analysis.config.BuildOptionDetails;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FeatureSet;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentClassSet;
import com.google.devtools.build.lib.analysis.config.OutputDirectories;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue;
import com.google.devtools.build.lib.analysis.test.CoverageConfiguration;
import com.google.devtools.build.lib.analysis.test.TestConfiguration;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider.StrictActionEnvConfiguration;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEventId;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEventId.ConfigurationId;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.Configuration;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration;
import com.google.devtools.build.lib.rules.android.BazelAndroidConfiguration;
import com.google.devtools.build.lib.rules.apple.AppleConfiguration;
import com.google.devtools.build.lib.rules.config.ConfigFeatureFlagConfiguration;
import com.google.devtools.build.lib.rules.cpp.CppConfiguration;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.rules.objc.ObjcConfiguration;
import com.google.devtools.build.lib.rules.proto.ProtoConfiguration;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import java.io.IOException;

/**
 * Exact materialized configuration snapshot with a finite fragment/class and cached-event closure.
 *
 * <p>Compose with all thirteen audited fragment codecs, snapshot-mode options, native option and
 * Starlark details, action environments and runtime-bound auxiliary codecs in one operation memo.
 * The enclosing authenticated envelope must bind every codec, the implementation/runtime and
 * BlazeDirectories/filesystem. No constructor derivation, fragment interning, key interning,
 * annotation lookup or dynamic class loading occurs during restoration. Null cache state is kept
 * without initializing events. Structural reservations are not total JVM heap accounting, and this
 * opt-in codec does not enable a production graph or pager.
 */
public final class NativeBuildConfigurationValueCodec
    implements ObjectCodec<BuildConfigurationValue> {
  public static final String FORMAT = "strict-native-build-configuration-v1";
  private static final int MAX_FRAGMENTS = 13;
  private static final int MAX_MAP = 65536;
  private static final ImmutableList<Class<? extends Fragment>> FRAGMENT_CLASSES =
      ImmutableList.of(
          StrictActionEnvConfiguration.class,
          ConfigFeatureFlagConfiguration.class,
          BazelAndroidConfiguration.class,
          ObjcConfiguration.class,
          ShellConfiguration.class,
          CoverageConfiguration.class,
          TestConfiguration.class,
          ProtoConfiguration.class,
          AndroidConfiguration.class,
          PlatformConfiguration.class,
          AppleConfiguration.class,
          CppConfiguration.class,
          JavaConfiguration.class);

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeBuildConfigurationValueCodec());
    registry.add(
        typed(
            Class.class,
            NativeBuildConfigurationValueCodec::writeClass,
            NativeBuildConfigurationValueCodec::readClass));
    registry.add(
        typed(
            ImmutableSortedMap.class,
            NativeBuildConfigurationValueCodec::writeFragments,
            NativeBuildConfigurationValueCodec::readFragments));
    registry.add(
        typed(
            BuildConfigurationEvent.class,
            NativeBuildConfigurationValueCodec::writeEvent,
            NativeBuildConfigurationValueCodec::readEvent));
    registry.add(
        typed(
            BuildEventId.class,
            NativeBuildConfigurationValueCodec::writeEventId,
            NativeBuildConfigurationValueCodec::readEventId));
    registry.add(
        typed(
            ConfigurationId.class,
            NativeBuildConfigurationValueCodec::writeConfigurationId,
            NativeBuildConfigurationValueCodec::readConfigurationId));
    registry.add(
        typed(
            BuildEvent.class,
            NativeBuildConfigurationValueCodec::writeEventProto,
            NativeBuildConfigurationValueCodec::readEventProto));
    registry.add(
        typed(
            Configuration.class,
            NativeBuildConfigurationValueCodec::writeConfigurationProto,
            NativeBuildConfigurationValueCodec::readConfigurationProto));
  }

  @Override
  public Class<BuildConfigurationValue> getEncodedClass() {
    return BuildConfigurationValue.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext c, BuildConfigurationValue value, CodedOutputStream out)
      throws IOException, SerializationException {
    if (value.getClass() != BuildConfigurationValue.class) {
      throw invalid("Unsupported configuration subclass");
    }
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(112);
    SerializationData data = value.serializationData();
    validate(data);
    c.serialize(data.outputDirectories(), out);
    c.serialize(data.fragments(), out);
    c.serialize(data.starlarkVisibleFragments(), out);
    c.serialize(data.workspaceName(), out);
    c.serialize(data.reservedActionMnemonics(), out);
    c.serialize(data.commandLineLimits(), out);
    c.serialize(data.globalMakeEnv(), out);
    c.serialize(data.actionEnv(), out);
    c.serialize(data.testEnv(), out);
    c.serialize(data.buildOptions(), out);
    c.serialize(data.options(), out);
    c.serialize(data.starlarkFlagDetails(), out);
    c.serialize(data.platformCpu(), out);
    c.serialize(data.mnemonic(), out);
    out.writeBoolNoTag(data.mnemonicDependsOnBaseline());
    c.serialize(data.commandLineBuildVariables(), out);
    c.serialize(data.buildOptionDetails(), out);
    c.serialize(data.defaultFeatures(), out);
    c.serialize(data.buildEvent(), out);
    c.serialize(data.buildEventId(), out);
  }

  @Override
  public BuildConfigurationValue deserialize(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    OutputDirectories directories = read(c, in, OutputDirectories.class);
    var fragments = checkedFragments(read(c, in, ImmutableSortedMap.class));
    var names = checkedNames(read(c, in, ImmutableMap.class));
    String workspace = read(c, in, String.class);
    var reserved = strings(read(c, in, ImmutableSet.class));
    CommandLineLimits limits = read(c, in, CommandLineLimits.class);
    var make = stringMap(read(c, in, ImmutableMap.class));
    ActionEnvironment actions = read(c, in, ActionEnvironment.class);
    ActionEnvironment tests = read(c, in, ActionEnvironment.class);
    BuildOptions options = read(c, in, BuildOptions.class);
    CoreOptions core = read(c, in, CoreOptions.class);
    StarlarkBuildSettingsDetailsValue details =
        read(c, in, StarlarkBuildSettingsDetailsValue.class);
    String cpu = read(c, in, String.class);
    String mnemonic = read(c, in, String.class);
    boolean baseline = readBoolean(in);
    var variables = stringMap(read(c, in, ImmutableMap.class));
    BuildOptionDetails optionDetails = read(c, in, BuildOptionDetails.class);
    FeatureSet features = read(c, in, FeatureSet.class);
    BuildConfigurationEvent event = nullable(c, in, BuildConfigurationEvent.class);
    BuildEventId id = nullable(c, in, BuildEventId.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(224);
    var data =
        new SerializationData(
            directories,
            fragments,
            names,
            workspace,
            reserved,
            limits,
            make,
            actions,
            tests,
            options,
            core,
            details,
            cpu,
            mnemonic,
            baseline,
            variables,
            optionDetails,
            features,
            event,
            id);
    validate(data);
    return BuildConfigurationValue.fromSerialization(data);
  }

  private static void validate(SerializationData data) throws SerializationException {
    checkedFragments(data.fragments());
    checkedNames(data.starlarkVisibleFragments());
    strings(data.reservedActionMnemonics());
    stringMap(data.globalMakeEnv());
    stringMap(data.commandLineBuildVariables());
    if (data.options() != data.buildOptions().get(CoreOptions.class)) {
      throw invalid("Configuration CoreOptions lost native alias");
    }
    for (Class<? extends Fragment> type : data.starlarkVisibleFragments().values()) {
      if (!data.fragments().containsKey(type)) {
        throw invalid("Visible fragment missing from native map");
      }
    }
    if (data.buildEvent() != null
        && (data.buildEventId() == null
            || data.buildEvent().getEventId() != data.buildEventId()
            || data.buildEvent().asStreamProto(null).getId() != data.buildEventId())) {
      throw invalid("Native configuration event cache lost its exact ID alias");
    }
  }

  private static int fragmentTag(Class<?> type) throws SerializationException {
    int index = FRAGMENT_CLASSES.indexOf(type);
    if (index < 0) {
      throw invalid("Unsupported native fragment class");
    }
    return index;
  }

  @SuppressWarnings("rawtypes")
  private static void writeClass(SerializationContext c, Class value, CodedOutputStream out)
      throws IOException, SerializationException {
    admission(c);
    out.writeUInt32NoTag(fragmentTag(value));
  }

  private static Class<?> readClass(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    admission(c);
    int tag = in.readUInt32();
    if (tag < 0 || tag >= FRAGMENT_CLASSES.size()) {
      throw invalid("Unknown native fragment class tag");
    }
    return FRAGMENT_CLASSES.get(tag);
  }

  @SuppressWarnings("unchecked")
  private static ImmutableSortedMap<Class<? extends Fragment>, Fragment> checkedFragments(
      ImmutableSortedMap<?, ?> map) throws SerializationException {
    if (map.comparator() != FragmentClassSet.LEXICAL_FRAGMENT_SORTER
        || map.size() > MAX_FRAGMENTS) {
      throw invalid("Unsupported native fragment comparator or size");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof Class<?> type)) {
        throw invalid("Invalid native fragment key");
      }
      fragmentTag(type);
      if (entry.getValue().getClass() != type) {
        throw invalid("Native fragment key/value type mismatch");
      }
    }
    return (ImmutableSortedMap<Class<? extends Fragment>, Fragment>) map;
  }

  @SuppressWarnings("rawtypes")
  private static void writeFragments(
      SerializationContext c, ImmutableSortedMap value, CodedOutputStream out)
      throws IOException, SerializationException {
    var map = checkedFragments(value);
    reserveMap(admission(c), map.size(), MAX_FRAGMENTS);
    out.writeUInt32NoTag(map.size());
    for (var entry : map.entrySet()) {
      c.serialize(entry.getKey(), out);
      c.serialize(entry.getValue(), out);
    }
  }

  private static ImmutableSortedMap<?, ?> readFragments(
      DeserializationContext c, CodedInputStream in) throws IOException, SerializationException {
    int size = in.readUInt32();
    reserveMap(admission(c), size, MAX_FRAGMENTS);
    var map =
        ImmutableSortedMap.<Class<? extends Fragment>, Fragment>orderedBy(
            FragmentClassSet.LEXICAL_FRAGMENT_SORTER);
    String previous = null;
    for (int i = 0; i < size; i++) {
      Class<?> type = read(c, in, Class.class);
      fragmentTag(type);
      Object value = c.deserialize(in);
      if (value == null
          || value.getClass() != type
          || (previous != null && previous.compareTo(type.getName()) >= 0)) {
        throw invalid("Invalid native fragment map order or type");
      }
      previous = type.getName();
      map.put(type.asSubclass(Fragment.class), (Fragment) value);
    }
    return map.buildOrThrow();
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<String, Class<? extends Fragment>> checkedNames(
      ImmutableMap<?, ?> map) throws SerializationException {
    if (map.size() > MAX_FRAGMENTS || map instanceof java.util.SortedMap) {
      throw invalid("Invalid visible fragment map");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof Class<?> type)) {
        throw invalid("Invalid visible fragment entry");
      }
      fragmentTag(type);
    }
    return (ImmutableMap<String, Class<? extends Fragment>>) map;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<String, String> stringMap(ImmutableMap<?, ?> map)
      throws SerializationException {
    if (map.size() > MAX_MAP) {
      throw invalid("Native configuration string map exceeds limit");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
        throw invalid("Invalid native configuration string map");
      }
    }
    return (ImmutableMap<String, String>) map;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableSet<String> strings(ImmutableSet<?> set) throws SerializationException {
    if (set.size() > MAX_MAP) {
      throw invalid("Native configuration string set exceeds limit");
    }
    for (Object value : set) {
      if (!(value instanceof String)) {
        throw invalid("Invalid native configuration string set");
      }
    }
    return (ImmutableSet<String>) set;
  }

  private static void reserveMap(Admission a, int size, int maximum) throws SerializationException {
    if (size < 0 || size > maximum) {
      throw invalid("Native configuration map size exceeds limit");
    }
    a.reserveCollection(size, 80, 96);
    a.reserveObjects(size + 2);
  }

  private static void nativeProto(Message message) throws SerializationException {
    if (!message.getUnknownFields().asMap().isEmpty()) {
      throw invalid("Unknown native configuration event fields");
    }
  }

  private static void writeEvent(
      SerializationContext c, BuildConfigurationEvent value, CodedOutputStream out)
      throws IOException, SerializationException {
    BuildEvent proto = value.asStreamProto(null);
    if (value.getEventId() != proto.getId()) {
      throw invalid("Native configuration event ID alias differs");
    }
    c.serialize(value.getEventId(), out);
    c.serialize(proto, out);
  }

  private static BuildConfigurationEvent readEvent(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    BuildEventId id = read(c, in, BuildEventId.class);
    BuildEvent proto = read(c, in, BuildEvent.class);
    if (id != proto.getId()) {
      throw invalid("Native configuration event ID alias differs");
    }
    admission(c).reserveBytes(32);
    return new BuildConfigurationEvent(id, proto);
  }

  private static void writeEventId(
      SerializationContext c, BuildEventId value, CodedOutputStream out)
      throws IOException, SerializationException {
    nativeProto(value);
    if (!value.hasConfiguration()) {
      throw invalid("Unsupported nonconfiguration event ID");
    }
    c.serialize(value.getConfiguration(), out);
  }

  private static BuildEventId readEventId(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    ConfigurationId id = read(c, in, ConfigurationId.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(96);
    return BuildEventId.newBuilder().setConfiguration(id).build();
  }

  private static void writeConfigurationId(
      SerializationContext c, ConfigurationId value, CodedOutputStream out)
      throws IOException, SerializationException {
    nativeProto(value);
    c.serialize(value.getId(), out);
  }

  private static ConfigurationId readConfigurationId(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    String id = read(c, in, String.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(96);
    return ConfigurationId.newBuilder().setId(id).build();
  }

  private static void writeEventProto(
      SerializationContext c, BuildEvent value, CodedOutputStream out)
      throws IOException, SerializationException {
    nativeProto(value);
    if (!value.hasId()
        || !value.hasConfiguration()
        || value.getChildrenCount() != 0
        || value.getLastMessage()) {
      throw invalid("Unsupported native configuration event payload");
    }
    c.serialize(value.getId(), out);
    c.serialize(value.getConfiguration(), out);
  }

  private static BuildEvent readEventProto(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    BuildEventId id = read(c, in, BuildEventId.class);
    Configuration configuration = read(c, in, Configuration.class);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(128);
    return BuildEvent.newBuilder().setId(id).setConfiguration(configuration).build();
  }

  private static void writeConfigurationProto(
      SerializationContext c, Configuration value, CodedOutputStream out)
      throws IOException, SerializationException {
    nativeProto(value);
    c.serialize(value.getMnemonic(), out);
    c.serialize(value.getPlatformName(), out);
    c.serialize(value.getCpu(), out);
    out.writeBoolNoTag(value.getIsTool());
    int size = value.getMakeVariableCount();
    reserveMap(admission(c), size, MAX_MAP);
    out.writeUInt32NoTag(size);
    for (var entry : value.getMakeVariableMap().entrySet()) {
      c.serialize(entry.getKey(), out);
      c.serialize(entry.getValue(), out);
    }
  }

  private static Configuration readConfigurationProto(DeserializationContext c, CodedInputStream in)
      throws IOException, SerializationException {
    String mnemonic = read(c, in, String.class),
        platform = read(c, in, String.class),
        cpu = read(c, in, String.class);
    boolean tool = readBoolean(in);
    int size = in.readUInt32();
    reserveMap(admission(c), size, MAX_MAP);
    admission(c).reserveObjects(2);
    admission(c).reserveBytes(160);
    var result =
        Configuration.newBuilder()
            .setMnemonic(mnemonic)
            .setPlatformName(platform)
            .setCpu(cpu)
            .setIsTool(tool);
    for (int i = 0; i < size; i++) {
      String key = read(c, in, String.class), value = read(c, in, String.class);
      if (result.containsMakeVariable(key)) {
        throw invalid("Duplicate native event make variable");
      }
      result.putMakeVariable(key, value);
    }
    return result.build();
  }
}
