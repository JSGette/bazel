// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.analysis.config.Scope;
import com.google.devtools.build.lib.analysis.config.Scope.ScopeDefinition;
import com.google.devtools.build.lib.analysis.config.Scope.ScopeType;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue.CustomExecScopeValue;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.Type;
import com.google.devtools.build.lib.packages.Types;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.starlark.java.eval.StarlarkInt;

/**
 * Exact Starlark setting metadata and scopes in the configuration's admitted local memo.
 *
 * <p>Compose with snapshot-mode strict options, its operation resource, and the common finite map
 * codecs. All nine actual collection occurrences are retained; there is no rule/package lookup or
 * reconstruction of defaults/scopes from current options. Raw values in defaults, on-leave values,
 * custom-exec values and current options share the options codec's snapshot dispatcher. The five
 * native build-setting Type singletons are finite reference constants, not dynamically loaded
 * classes. The enclosing envelope supplies runtime identity and integrity. These codecs do not
 * account for all JVM heap or enable a production configuration pager.
 */
public final class NativeStarlarkConfigurationCodecs {
  public static final String FORMAT = "strict-native-starlark-configuration-v1";
  private static final int MAX_COLLECTION = 65536;

  private NativeStarlarkConfigurationCodecs() {}

  public static void registerWith(
      ObjectCodecRegistry.Builder registry, NativeBuildOptionsCodec options) {
    Objects.requireNonNull(options);
    if (!options.supportsSnapshotValues()) {
      throw new IllegalArgumentException("Starlark configuration requires snapshot-mode options");
    }
    registry.addReferenceConstant(StarlarkBuildSettingsDetailsValue.EMPTY);
    registry.addReferenceConstant(Type.INTEGER);
    registry.addReferenceConstant(Type.BOOLEAN);
    registry.addReferenceConstant(Type.STRING);
    registry.addReferenceConstant(Types.STRING_LIST);
    registry.addReferenceConstant(Types.STRING_SET);
    registry.add(new DetailsCodec());
    registry.add(new ScopeCodec());
    registry.add(new ScopeTypeCodec());
    registry.add(new ScopeDefinitionCodec());
    registry.add(new CustomExecCodec(options));
  }

  private static final class DetailsCodec
      implements ObjectCodec<StarlarkBuildSettingsDetailsValue> {
    @Override
    public Class<StarlarkBuildSettingsDetailsValue> getEncodedClass() {
      return StarlarkBuildSettingsDetailsValue.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext c, StarlarkBuildSettingsDetailsValue value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      c.serialize(elements(value.buildSettings(), Label.class), out);
      c.serialize(rawMap(value.buildSettingToDefault()), out);
      c.serialize(typeMap(value.buildSettingToType()), out);
      c.serialize(elements(value.buildSettingIsAllowsMultiple(), Label.class), out);
      c.serialize(labelMap(value.aliasToActual(), Label.class), out);
      c.serialize(labelMap(value.customExecScopeValues(), CustomExecScopeValue.class), out);
      c.serialize(labelMap(value.buildSettingToScopeType(), ScopeType.class), out);
      c.serialize(rawMap(value.buildSettingToOnLeaveScopeValue()), out);
      c.serialize(labelMap(value.projectScopes(), Scope.class), out);
    }

    @Override
    public StarlarkBuildSettingsDetailsValue deserialize(
        DeserializationContext c, CodedInputStream in) throws SerializationException, IOException {
      ImmutableSet<Label> settings = elements(read(c, in, ImmutableSet.class), Label.class);
      ImmutableMap<Label, Object> defaults = rawMap(read(c, in, ImmutableMap.class));
      ImmutableMap<Label, Type<?>> types = typeMap(read(c, in, ImmutableMap.class));
      ImmutableSet<Label> multiple = elements(read(c, in, ImmutableSet.class), Label.class);
      ImmutableMap<Label, Label> aliases = labelMap(read(c, in, ImmutableMap.class), Label.class);
      ImmutableMap<Label, CustomExecScopeValue> custom =
          labelMap(read(c, in, ImmutableMap.class), CustomExecScopeValue.class);
      ImmutableMap<Label, ScopeType> scopeTypes =
          labelMap(read(c, in, ImmutableMap.class), ScopeType.class);
      ImmutableMap<Label, Object> onLeave = rawMap(read(c, in, ImmutableMap.class));
      ImmutableMap<Label, Scope> scopes = labelMap(read(c, in, ImmutableMap.class), Scope.class);
      admission(c).reserveBytes(56);
      return new StarlarkBuildSettingsDetailsValue(
          settings, defaults, types, multiple, aliases, custom, scopeTypes, onLeave, scopes);
    }
  }

  private static final class ScopeCodec implements ObjectCodec<Scope> {
    @Override
    public Class<Scope> getEncodedClass() {
      return Scope.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, Scope value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      if (value.scopeType() == null) {
        throw invalid("Missing native scope type");
      }
      c.serialize(value.scopeType(), out);
      c.serialize(value.scopeDefinition(), out);
    }

    @Override
    public Scope deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      ScopeType type = read(c, in, ScopeType.class);
      ScopeDefinition definition = nullable(c, in, ScopeDefinition.class);
      admission(c).reserveBytes(32);
      return new Scope(type, definition);
    }
  }

  private static final class ScopeTypeCodec implements ObjectCodec<ScopeType> {
    @Override
    public Class<ScopeType> getEncodedClass() {
      return ScopeType.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, ScopeType value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      c.serialize(value.scopeType(), out);
    }

    @Override
    public ScopeType deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      String type = read(c, in, String.class);
      admission(c).reserveBytes(24);
      try {
        return new ScopeType(type);
      } catch (IllegalArgumentException e) {
        throw new SerializationException("Invalid native scope type", e);
      }
    }
  }

  private static final class ScopeDefinitionCodec implements ObjectCodec<ScopeDefinition> {
    @Override
    public Class<ScopeDefinition> getEncodedClass() {
      return ScopeDefinition.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, ScopeDefinition value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      c.serialize(elements(value.ownedCodePaths(), String.class), out);
    }

    @Override
    public ScopeDefinition deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      ImmutableSet<String> paths = elements(read(c, in, ImmutableSet.class), String.class);
      admission(c).reserveBytes(24);
      return new ScopeDefinition(paths);
    }
  }

  private record CustomExecCodec(NativeBuildOptionsCodec options)
      implements ObjectCodec<CustomExecScopeValue> {
    @Override
    public Class<CustomExecScopeValue> getEncodedClass() {
      return CustomExecScopeValue.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, CustomExecScopeValue value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      if (value.flag() == null || value.hostFlag() == null) {
        throw invalid("Missing custom execution scope flag");
      }
      c.serialize(value.flag(), out);
      options.writeSnapshotStarlark(c, value.flagDefault(), out);
      c.serialize(value.hostFlag(), out);
      options.writeSnapshotStarlark(c, value.hostFlagDefault(), out);
    }

    @Override
    public CustomExecScopeValue deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      Label flag = read(c, in, Label.class);
      Object value = options.readSnapshotStarlark(c, in);
      Label host = read(c, in, Label.class);
      Object hostValue = options.readSnapshotStarlark(c, in);
      admission(c).reserveBytes(40);
      return new CustomExecScopeValue(flag, value, host, hostValue);
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> ImmutableSet<T> elements(ImmutableSet<?> values, Class<T> type)
      throws SerializationException {
    if (values == null || values.size() > MAX_COLLECTION) {
      throw invalid("Missing or oversized native scope set");
    }
    for (Object value : values) {
      if (!type.isInstance(value)) {
        throw invalid("Wrong native scope set element type");
      }
    }
    return (ImmutableSet<T>) values;
  }

  @SuppressWarnings("unchecked")
  private static <T> ImmutableMap<Label, T> labelMap(ImmutableMap<?, ?> values, Class<T> type)
      throws SerializationException {
    if (values == null || values.size() > MAX_COLLECTION) {
      throw invalid("Missing or oversized native setting map");
    }
    for (var entry : values.entrySet()) {
      if (!(entry.getKey() instanceof Label) || !type.isInstance(entry.getValue())) {
        throw invalid("Wrong native setting map key/value type");
      }
    }
    return (ImmutableMap<Label, T>) values;
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static ImmutableMap<Label, Type<?>> typeMap(ImmutableMap<?, ?> values)
      throws SerializationException {
    labelMap(values, Type.class);
    for (Object value : values.values()) {
      if (value != Type.INTEGER
          && value != Type.BOOLEAN
          && value != Type.STRING
          && value != Types.STRING_LIST
          && value != Types.STRING_SET) {
        throw invalid("Unknown native build-setting type");
      }
    }
    return (ImmutableMap) values;
  }

  private static ImmutableMap<Label, Object> rawMap(ImmutableMap<?, ?> values)
      throws SerializationException {
    var result = labelMap(values, Object.class);
    for (Object value : result.values()) {
      // The common map's raw dispatcher checks bounded recursive contents and exact runtime shapes.
      // This field guard rejects maps that were validly decoded for another metadata field.
      if (!(value instanceof Boolean
          || value instanceof String
          || value instanceof Integer
          || value instanceof StarlarkInt
          || value instanceof Label
          || value instanceof List<?>
          || value instanceof Set<?>)) {
        throw invalid("Unexpected native build-setting default/on-leave value");
      }
    }
    return result;
  }
}
