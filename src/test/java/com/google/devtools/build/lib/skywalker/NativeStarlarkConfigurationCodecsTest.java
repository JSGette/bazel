// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.Scope;
import com.google.devtools.build.lib.analysis.config.Scope.ScopeDefinition;
import com.google.devtools.build.lib.analysis.config.Scope.ScopeType;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue;
import com.google.devtools.build.lib.analysis.starlark.StarlarkBuildSettingsDetailsValue.CustomExecScopeValue;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.Type;
import com.google.devtools.build.lib.packages.Types;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skyframe.util.SkyframeExecutorTestUtils;
import com.google.devtools.build.skyframe.EvaluationResult;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native five-type setting metadata, project/custom-exec scopes and shared captured values. */
@RunWith(JUnit4.class)
public final class NativeStarlarkConfigurationCodecsTest extends BuildViewTestCase {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 100000, 16L << 20);
  private static final Label FLAG = Label.parseCanonicalUnchecked("//flags:items");
  private static final Label HOST = Label.parseCanonicalUnchecked("//flags:host_items");
  private static final Label ALIAS = Label.parseCanonicalUnchecked("//flags:alias");

  private static NativeBuildOptionsCodec optionsCodec() {
    return NativeBuildOptionsCodec.forSnapshots(
        ImmutableList.of(CoreOptions.class), "c".repeat(64));
  }

  private static ObjectCodecRegistry.Builder registry() {
    var options = optionsCodec();
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(registry, options);
    NativeStarlarkConfigurationCodecs.registerWith(registry, options);
    return registry;
  }

  private byte[] encode(Object value) throws SerializationException {
    return encode(registry(), value);
  }

  private byte[] encode(ObjectCodecRegistry.Builder registry, Object value)
      throws SerializationException {
    var out = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS, true)
        .serializeMemoizedToStream(value, out, 256);
    return out.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS, true)
        .deserializeMemoized(bytes);
  }

  private StarlarkBuildSettingsDetailsValue evaluate(ImmutableSet<Label> settings)
      throws Exception {
    var key = StarlarkBuildSettingsDetailsValue.Key.create(settings, ImmutableSet.of());
    EvaluationResult<StarlarkBuildSettingsDetailsValue> result =
        SkyframeExecutorTestUtils.evaluate(getSkyframeExecutor(), key, false, reporter);
    if (result.hasError()) {
      throw result.getError(key).getException();
    }
    return result.get(key);
  }

  @Test
  public void actualFunctionBuildsAllFiveTypesAndCustomScopesWhichRestoreWithoutRuleLookup()
      throws Exception {
    scratch.file(
        "flags/defs.bzl",
        """
        def _impl(ctx):
            return []
        bool_flag = rule(implementation = _impl, build_setting = config.bool(flag = True),
            attrs = {"scope": attr.string(default = "target"),
                     "on_leave_scope": attr.bool(default = False)})
        int_flag = rule(implementation = _impl, build_setting = config.int(flag = True))
        string_flag = rule(implementation = _impl, build_setting = config.string(flag = True))
        list_flag = rule(implementation = _impl, build_setting = config.string_list(flag = True),
            attrs = {"scope": attr.string(default = "exec:--//flags:host_items")})
        set_flag = rule(implementation = _impl, build_setting = config.string_set(flag = True))
        """);
    scratch.file(
        "flags/BUILD",
        """
        load(":defs.bzl", "bool_flag", "int_flag", "string_flag", "list_flag", "set_flag")
        bool_flag(name = "enabled", build_setting_default = True, on_leave_scope = False)
        int_flag(name = "number", build_setting_default = 42)
        string_flag(name = "text", build_setting_default = "captured")
        list_flag(name = "items", build_setting_default = ["a", "b"])
        list_flag(name = "host_items", build_setting_default = ["host"], scope = "universal")
        set_flag(name = "members", build_setting_default = set(["b", "a"]))
        alias(name = "alias", actual = ":items")
        """);
    var selected =
        ImmutableSet.of(ALIAS, label("enabled"), label("number"), label("text"), label("members"));
    var source = evaluate(selected);
    assertThat(source.buildSettingToType().values())
        .containsExactly(
            Type.INTEGER, Type.BOOLEAN, Type.STRING, Types.STRING_LIST, Types.STRING_SET);
    assertThat(source.customExecScopeValues()).containsKey(FLAG);
    byte[] bytes = encode(source);
    var restored = (StarlarkBuildSettingsDetailsValue) decode(bytes);
    assertThat(restored).isEqualTo(source);
    assertThat(restored).isNotSameInstanceAs(source);
    assertThat(restored.buildSettings()).containsExactlyElementsIn(selected).inOrder();
    assertThat(restored.scopeTypeOf(FLAG)).isEqualTo("exec:--//flags:host_items");
    assertThat(restored.scopeTypeOf(ALIAS)).isEqualTo(ScopeType.DEFAULT);
    assertThat(restored.customExecScopeValues().get(FLAG).flagDefault())
        .isSameInstanceAs(restored.buildSettingToDefault().get(FLAG));
    for (var entry : source.buildSettingToType().entrySet()) {
      assertThat(restored.buildSettingToType().get(entry.getKey()))
          .isSameInstanceAs(entry.getValue());
    }
  }

  private static Label label(String name) {
    return Label.parseCanonicalUnchecked("//flags:" + name);
  }

  private static StarlarkBuildSettingsDetailsValue details(Object shared, Object host) {
    var scopeType = new ScopeType(ScopeType.PROJECT);
    var scope = new Scope(scopeType, new ScopeDefinition(ImmutableSet.of("//project", "//shared")));
    ImmutableMap<Label, Object> values = ImmutableMap.of(FLAG, shared, HOST, host);
    return new StarlarkBuildSettingsDetailsValue(
        ImmutableSet.of(ALIAS, HOST),
        values,
        ImmutableMap.of(FLAG, Types.STRING_LIST, HOST, Types.STRING_LIST),
        ImmutableSet.of(FLAG),
        ImmutableMap.of(ALIAS, FLAG),
        ImmutableMap.of(FLAG, new CustomExecScopeValue(FLAG, shared, HOST, host)),
        ImmutableMap.of(FLAG, scopeType),
        values,
        ImmutableMap.of(FLAG, scope));
  }

  @Test
  public void currentOptionsDefaultsOnLeaveCustomExecAndExternalViewsShareOneMemoInBothOrders()
      throws Exception {
    for (boolean optionsFirst : new boolean[] {false, true}) {
      var shared = ImmutableList.of("first", "second");
      var distinct = ImmutableList.copyOf(new ArrayList<>(shared));
      var details = details(shared, distinct);
      var options =
          BuildOptions.builder()
              .merge(BuildOptions.of(ImmutableList.of(CoreOptions.class)))
              .addStarlarkOption(FLAG, shared)
              .addStarlarkOption(HOST, distinct)
              .build();
      Object[] page = {
        optionsFirst ? options : details,
        optionsFirst ? details : options,
        details.buildSettingToDefault(),
        details.projectScopes().get(FLAG),
        details,
        StarlarkBuildSettingsDetailsValue.EMPTY
      };
      Object[] restored = (Object[]) decode(encode(page));
      var decodedOptions = (BuildOptions) restored[optionsFirst ? 0 : 1];
      var decoded = (StarlarkBuildSettingsDetailsValue) restored[optionsFirst ? 1 : 0];
      assertThat(decoded.buildSettingToDefault()).isSameInstanceAs(restored[2]);
      assertThat(decoded.buildSettingToDefault())
          .isSameInstanceAs(decoded.buildSettingToOnLeaveScopeValue());
      assertThat(decoded.buildSettingToDefault().get(FLAG))
          .isSameInstanceAs(decodedOptions.getStarlarkOptions().get(FLAG));
      assertThat(decoded.buildSettingToDefault().get(HOST))
          .isSameInstanceAs(decodedOptions.getStarlarkOptions().get(HOST));
      assertThat(decoded.buildSettingToDefault().get(FLAG))
          .isNotSameInstanceAs(decoded.buildSettingToDefault().get(HOST));
      assertThat(decoded.customExecScopeValues().get(FLAG).flagDefault())
          .isSameInstanceAs(decoded.buildSettingToDefault().get(FLAG));
      assertThat(decoded.projectScopeOf(ALIAS)).isSameInstanceAs(restored[3]);
      assertThat(decoded.projectScopeOf(ALIAS).scopeType())
          .isSameInstanceAs(decoded.buildSettingToScopeType().get(FLAG));
      assertThat(decoded.covers(ImmutableSet.of(ALIAS))).isTrue();
      assertThat(decoded.hasProjectScopedBuildSettings()).isTrue();
      assertThat(decoded).isSameInstanceAs(restored[4]);
      assertThat(restored[5]).isSameInstanceAs(StarlarkBuildSettingsDetailsValue.EMPTY);
    }
  }

  @Test
  public void scopeRecordsKeepNullableDefinitionAndSharedPathSetsWithoutCanonicalizingEquals()
      throws Exception {
    var paths = ImmutableSet.of("//one", "//two");
    var type = new ScopeType(ScopeType.PROJECT);
    var definition = new ScopeDefinition(paths);
    var first = new Scope(type, definition);
    var other = new Scope(new ScopeType(ScopeType.PROJECT), new ScopeDefinition(paths));
    Object[] decoded =
        (Object[]) decode(encode(new Object[] {first, other, new Scope(type, null), paths, first}));
    var a = (Scope) decoded[0];
    var b = (Scope) decoded[1];
    assertThat(a).isEqualTo(b);
    assertThat(a).isNotSameInstanceAs(b);
    assertThat(a.scopeType()).isNotSameInstanceAs(b.scopeType());
    assertThat(a.scopeDefinition()).isNotSameInstanceAs(b.scopeDefinition());
    assertThat(a.scopeDefinition().ownedCodePaths()).isSameInstanceAs(decoded[3]);
    assertThat(b.scopeDefinition().ownedCodePaths()).isSameInstanceAs(decoded[3]);
    assertThat(((Scope) decoded[2]).scopeDefinition()).isNull();
    assertThat(a.scopeType()).isSameInstanceAs(((Scope) decoded[2]).scopeType());
    assertThat(a).isSameInstanceAs(decoded[4]);
  }

  private record Retired(byte[] bytes, WeakReference<StarlarkBuildSettingsDetailsValue> source) {}

  private Retired retire() throws Exception {
    var source = details(ImmutableList.of("a", "b"), ImmutableList.of("host"));
    return new Retired(encode(source), new WeakReference<>(source));
  }

  @Test
  public void sourceMetadataCanBeCollectedBeforeFreshRead() throws Exception {
    Retired value = retire();
    GcFinalization.awaitClear(value.source());
    var restored = (StarlarkBuildSettingsDetailsValue) decode(value.bytes());
    assertThat(restored.projectScopeOf(ALIAS).scopeDefinition().ownedCodePaths())
        .containsExactly("//project", "//shared");
  }

  private record ScopeWire(Object type, Object definition) implements ObjectCodec<Scope> {
    @Override
    public Class<Scope> getEncodedClass() {
      return Scope.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, Scope unused, CodedOutputStream out)
        throws SerializationException, IOException {
      c.serialize(type, out);
      c.serialize(definition, out);
    }

    @Override
    public Scope deserialize(DeserializationContext c, CodedInputStream in) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  public void wrongScopeFieldsUnsupportedTypesAndMetadataAsDefaultFailClosed() throws Exception {
    Scope source = new Scope(new ScopeType(ScopeType.PROJECT), null);
    for (ScopeWire wire :
        new ScopeWire[] {
          new ScopeWire("project", null), new ScopeWire(source.scopeType(), "paths")
        }) {
      byte[] bytes = encode(registry().add(wire), source);
      assertThrows(SerializationException.class, () -> decode(bytes));
    }
    assertThrows(
        SerializationException.class, () -> encode(details(source, ImmutableList.of("host"))));
    var valid = details(ImmutableList.of("value"), ImmutableList.of("host"));
    var badType =
        new StarlarkBuildSettingsDetailsValue(
            valid.buildSettings(),
            valid.buildSettingToDefault(),
            ImmutableMap.of(FLAG, Type.STRING_NO_INTERN),
            valid.buildSettingIsAllowsMultiple(),
            valid.aliasToActual(),
            valid.customExecScopeValues(),
            valid.buildSettingToScopeType(),
            valid.buildSettingToOnLeaveScopeValue(),
            valid.projectScopes());
    assertThrows(SerializationException.class, () -> encode(badType));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NativeStarlarkConfigurationCodecs.registerWith(
                ObjectCodecRegistry.newBuilder(),
                new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), "c".repeat(64))));
  }

  @Test
  public void missingSnapshotResourceAndSmallBudgetsFailClosed() throws Exception {
    var source = details(ImmutableList.of("a", "b"), ImmutableList.of("host"));
    byte[] bytes = encode(source);
    assertThrows(
        SerializationException.class,
        () ->
            NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS)
                .deserializeMemoized(bytes));
    for (SerializationLimits limits :
        new SerializationLimits[] {
          new SerializationLimits(2, 10000, 64, 65536, 100000, 16L << 20),
          new SerializationLimits(100000, 10000, 64, 65536, 100000, 128)
        }) {
      assertThrows(
          SerializationException.class,
          () ->
              NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits, true)
                  .deserializeMemoized(bytes));
    }
  }
}
