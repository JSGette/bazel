// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.BuildConfigurationEvent;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue.SerializationData;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentClassSet;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.buildeventstream.BuildEventIdUtil;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEvent;
import com.google.devtools.build.lib.buildeventstream.BuildEventStreamProtos.BuildEventId;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.common.options.OptionDefinition;
import com.google.protobuf.UnknownFieldSet;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import net.starlark.java.eval.StarlarkInt;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact native configuration state, with no graph or fragment interner used on decode. */
@RunWith(JUnit4.class)
public final class NativeBuildConfigurationValueCodecTest extends BuildViewTestCase {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(500000, 100000, 128, 65536, 1000000, 64L << 20);

  private ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    var options =
        NativeBuildOptionsCodec.forSnapshots(
            ruleClassProvider.getFragmentRegistry().getOptionsClasses(), "f".repeat(64));
    NativeAnalysisObjectCodecs.addTo(registry, options);
    NativeConfigurationFragmentsCodec.registerWith(registry);
    NativeShellAndCoverageFragmentCodecs.registerWith(registry);
    NativeTestConfigurationCodec.registerWith(registry);
    NativeProtoConfigurationCodec.registerWith(registry);
    NativeAndroidConfigurationCodec.registerWith(registry);
    NativePlatformConfigurationCodec.registerWith(registry);
    NativeAppleConfigurationCodec.registerWith(registry);
    NativeCppConfigurationCodec.registerWith(registry);
    NativeJavaConfigurationCodec.registerWith(registry);
    NativeActionEnvironmentCodec.registerWith(registry);
    NativeConfigurationAuxiliaryCodecs.registerWith(
        registry, getTargetConfiguration().getDirectories());
    NativeStarlarkConfigurationCodecs.registerWith(registry, options);
    registry.add(new NativeBuildOptionDetailsCodec(options));
    NativeBuildConfigurationValueCodec.registerWith(registry);
    return registry;
  }

  private byte[] encode(Object value) throws SerializationException {
    var out = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS, true)
        .serializeMemoizedToStream(value, out, 256);
    return out.toByteArray();
  }

  private Object decode(byte[] value) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS, true)
        .deserializeMemoized(value);
  }

  private static BuildConfigurationValue copy(
      SerializationData d, BuildOptions options, BuildConfigurationEvent event, BuildEventId id) {
    return BuildConfigurationValue.fromSerialization(
        new SerializationData(
            d.outputDirectories(),
            d.fragments(),
            d.starlarkVisibleFragments(),
            d.workspaceName(),
            d.reservedActionMnemonics(),
            d.commandLineLimits(),
            d.globalMakeEnv(),
            d.actionEnv(),
            d.testEnv(),
            options,
            options.get(CoreOptions.class),
            d.starlarkFlagDetails(),
            d.platformCpu(),
            d.mnemonic(),
            d.mnemonicDependsOnBaseline(),
            d.commandLineBuildVariables(),
            d.buildOptionDetails(),
            d.defaultFeatures(),
            event,
            id));
  }

  private static void assertBehavior(
      BuildConfigurationValue source, BuildConfigurationValue restored) {
    assertThat(restored).isEqualTo(source);
    assertThat(restored).isNotSameInstanceAs(source);
    var a = source.serializationData();
    var b = restored.serializationData();
    assertThat(b.workspaceName()).isEqualTo(a.workspaceName());
    assertThat(b.mnemonic()).isEqualTo(a.mnemonic());
    assertThat(b.platformCpu()).isEqualTo(a.platformCpu());
    assertThat(b.mnemonicDependsOnBaseline()).isEqualTo(a.mnemonicDependsOnBaseline());
    assertThat(b.outputDirectories().serializationData())
        .isEqualTo(a.outputDirectories().serializationData());
    assertThat(b.globalMakeEnv()).isEqualTo(a.globalMakeEnv());
    assertThat(b.commandLineBuildVariables()).isEqualTo(a.commandLineBuildVariables());
    assertThat(b.commandLineLimits().maxLength).isEqualTo(a.commandLineLimits().maxLength);
    assertThat(b.defaultFeatures()).isEqualTo(a.defaultFeatures());
    assertThat(b.options()).isSameInstanceAs(b.buildOptions().get(CoreOptions.class));
    assertThat(restored.getFragments().keySet())
        .containsExactlyElementsIn(source.getFragments().keySet())
        .inOrder();
    for (Class<? extends Fragment> type : source.getFragments().keySet()) {
      assertThat(restored.getFragment(type).getClass()).isSameInstanceAs(type);
      assertThat(restored.getFragment(type)).isNotSameInstanceAs(source.getFragment(type));
    }
    assertThat(restored.getStarlarkFragmentNames())
        .containsExactlyElementsIn(source.getStarlarkFragmentNames())
        .inOrder();
    for (String name : source.getStarlarkFragmentNames()) {
      assertThat(restored.getStarlarkFragmentByName(name))
          .isSameInstanceAs(source.getStarlarkFragmentByName(name));
    }
    var expectedEvents = new StoredEventHandler();
    var actualEvents = new StoredEventHandler();
    source.reportInvalidOptions(expectedEvents);
    restored.reportInvalidOptions(actualEvents);
    assertThat(actualEvents.getEvents())
        .containsExactlyElementsIn(expectedEvents.getEvents())
        .inOrder();
    assertThat(restored.toBuildEvent()).isEqualTo(source.toBuildEvent());
  }

  @Test
  public void realNativeTargetExecutionAndTrimmedFilegroupConfigurationsRestore() throws Exception {
    useConfiguration(
        "--compilation_mode=opt",
        "--define=probe=target",
        "--action_env=VALUE=target",
        "--host_action_env=VALUE=exec",
        "--test_arg=target-only");
    scratch.file("probe/BUILD", "filegroup(name='files', srcs=['input.txt'])");
    scratch.file("probe/input.txt", "input");
    var target = getConfiguredTarget("//probe:files");
    assertThat(target).isNotNull();
    for (var source :
        ImmutableList.of(
            getTargetConfiguration(), getExecConfiguration(), getConfiguration(target))) {
      var restored = (BuildConfigurationValue) decode(encode(source));
      assertBehavior(source, restored);
      assertThat(restored.getKey()).isEqualTo(source.getKey());
    }
  }

  @Test
  public void nativeNoConfigTargetKeepsItsEmptyFragmentMap() throws Exception {
    scratch.file("independent/BUILD", "constraint_setting(name='setting')");
    var target = getConfiguredTarget("//independent:setting");
    assertThat(target).isNotNull();
    var source = getConfiguration(target);
    assertThat(source.getOptions().hasNoConfig()).isTrue();
    assertThat(source.getFragments()).isEmpty();
    var restored = (BuildConfigurationValue) decode(encode(source));
    assertBehavior(source, restored);
    assertThat(restored.getFragments().comparator())
        .isSameInstanceAs(FragmentClassSet.LEXICAL_FRAGMENT_SORTER);
  }

  @Test
  public void nativeConfigurationWithAllFiveStarlarkSettingTypesRestoresItsActualMetadata()
      throws Exception {
    scratch.file(
        "settings/defs.bzl",
        """
        def _impl(ctx):
            return []
        bool_flag = rule(implementation = _impl, build_setting = config.bool(flag = True))
        int_flag = rule(implementation = _impl, build_setting = config.int(flag = True))
        string_flag = rule(implementation = _impl, build_setting = config.string(flag = True))
        list_flag = rule(implementation = _impl, build_setting = config.string_list(flag = True))
        set_flag = rule(implementation = _impl, build_setting = config.string_set(flag = True))
        """);
    scratch.file(
        "settings/BUILD",
        """
        load(":defs.bzl", "bool_flag", "int_flag", "string_flag", "list_flag", "set_flag")
        bool_flag(name="enabled", build_setting_default=False)
        int_flag(name="number", build_setting_default=1)
        string_flag(name="text", build_setting_default="before")
        list_flag(name="items", build_setting_default=["before"])
        set_flag(name="members", build_setting_default=set(["before"]))
        """);
    var options =
        BuildOptions.builder()
            .merge(getTargetConfiguration().getOptions())
            .addStarlarkOption(Label.parseCanonicalUnchecked("//settings:enabled"), true)
            .addStarlarkOption(
                Label.parseCanonicalUnchecked("//settings:number"), StarlarkInt.of(7))
            .addStarlarkOption(Label.parseCanonicalUnchecked("//settings:text"), "after")
            .addStarlarkOption(
                Label.parseCanonicalUnchecked("//settings:items"), ImmutableList.of("after"))
            .addStarlarkOption(
                Label.parseCanonicalUnchecked("//settings:members"), ImmutableSet.of("after"))
            .build();
    var source = getSkyframeExecutor().createConfiguration(reporter, options, false);
    assertThat(source.starlarkFlagDetails().buildSettings()).hasSize(5);
    var restored = (BuildConfigurationValue) decode(encode(source));
    assertBehavior(source, restored);
    assertThat(restored.starlarkFlagDetails()).isEqualTo(source.starlarkFlagDetails());
    assertThat(restored.getOptions().getStarlarkOptions())
        .isEqualTo(source.getOptions().getStarlarkOptions());
    assertThat(
            restored
                .serializationData()
                .buildOptionDetails()
                .getOptionValue(Label.parseCanonicalUnchecked("//settings:items")))
        .isSameInstanceAs(
            restored
                .getOptions()
                .getStarlarkOptions()
                .get(Label.parseCanonicalUnchecked("//settings:items")));
  }

  @Test
  public void nullIdOnlyAndInitializedCacheStatesAreObservedWithoutForcingEvents()
      throws Exception {
    var base = getTargetConfiguration().serializationData();
    for (int state = 0; state < 3; state++) {
      var source = copy(base, base.buildOptions(), null, null);
      if (state >= 1) {
        source.getEventId();
      }
      if (state == 2) {
        source.toBuildEvent();
      }
      var before = source.serializationData();
      var restored = (BuildConfigurationValue) decode(encode(source));
      var after = restored.serializationData();
      assertThat(after.buildEventId() == null).isEqualTo(state == 0);
      assertThat(after.buildEvent() == null).isEqualTo(state < 2);
      assertThat(source.serializationData().buildEvent()).isSameInstanceAs(before.buildEvent());
      assertBehavior(source, restored);
    }
  }

  @Test
  public void eventIdProtoAndMaterializedStringAliasesRemainSharedAcrossFreshReaders()
      throws Exception {
    var source = getTargetConfiguration();
    var event = source.toBuildEvent();
    var proto = event.asStreamProto(null);
    Object[] page = {
      source,
      event,
      source.getEventId(),
      proto,
      proto.getConfiguration(),
      proto.getId().getConfiguration(),
      source.getMnemonic()
    };
    byte[] bytes = encode(page);
    for (int i = 0; i < 3; i++) {
      var restored = (Object[]) decode(bytes);
      var value = (BuildConfigurationValue) restored[0];
      var e = (BuildConfigurationEvent) restored[1];
      var p = (BuildEvent) restored[3];
      assertThat(value.toBuildEvent()).isSameInstanceAs(e);
      assertThat(value.getEventId()).isSameInstanceAs(restored[2]);
      assertThat(e.getEventId()).isSameInstanceAs(p.getId());
      assertThat(e.asStreamProto(null)).isSameInstanceAs(p);
      assertThat(p.getConfiguration()).isSameInstanceAs(restored[4]);
      assertThat(p.getId().getConfiguration()).isSameInstanceAs(restored[5]);
      assertThat(p.getConfiguration().getMnemonic()).isSameInstanceAs(restored[6]);
      assertThat(p).isEqualTo(proto);
    }
  }

  @Test
  public void cachedEventSnapshotIsNotRecomputedFromTheCurrentOptionsOccurrence() throws Exception {
    var nativeSource = getTargetConfiguration();
    var event = nativeSource.toBuildEvent();
    var base = nativeSource.serializationData();
    BuildOptions changed = base.buildOptions().clone();
    OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
        .filter(o -> o.getOptionName().equals("cpu"))
        .findFirst()
        .orElseThrow()
        .setValue(changed.get(CoreOptions.class), "later-cpu");
    OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
        .filter(o -> o.getOptionName().equals("incompatible_bep_cpu_from_platform"))
        .findFirst()
        .orElseThrow()
        .setValue(changed.get(CoreOptions.class), false);
    // A detached exact snapshot keeps an earlier observed event alongside a fresh options
    // occurrence. The already hashed native graph key is never mutated by this fixture.
    var source = copy(base, changed, event, base.buildEventId());
    var restored = (BuildConfigurationValue) decode(encode(source));
    assertThat(restored.getCpu()).isEqualTo("later-cpu");
    assertThat(restored.toBuildEvent()).isEqualTo(event);
    assertThat(restored.toBuildEvent().asStreamProto(null).getConfiguration().getCpu())
        .isNotEqualTo("later-cpu");
    assertThat(
            copy(restored.serializationData(), restored.getOptions(), null, null)
                .toBuildEvent()
                .asStreamProto(null)
                .getConfiguration()
                .getCpu())
        .isEqualTo("later-cpu");
  }

  @Test
  public void equalConfigurationsKeepDistinctWrappersAndShareOnlyOriginalFragmentMaps()
      throws Exception {
    var a = getTargetConfiguration();
    var d = a.serializationData();
    var b = copy(d, d.buildOptions(), null, null);
    var source = new Object[] {a, b, a, d.fragments(), d.starlarkVisibleFragments(), d.options()};
    var restored = (Object[]) decode(encode(source));
    var first = (BuildConfigurationValue) restored[0];
    var second = (BuildConfigurationValue) restored[1];
    assertThat(first).isEqualTo(second);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first).isSameInstanceAs(restored[2]);
    assertThat(first.serializationData().fragments()).isSameInstanceAs(restored[3]);
    assertThat(second.serializationData().fragments()).isSameInstanceAs(restored[3]);
    assertThat(first.serializationData().starlarkVisibleFragments()).isSameInstanceAs(restored[4]);
    assertThat(first.getOptions().get(CoreOptions.class)).isSameInstanceAs(restored[5]);
    assertThat(first.serializationData().fragments()).isNotSameInstanceAs(d.fragments());
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<?>> references) {}

  private Forgotten forgetDecodedConfiguration() throws Exception {
    var source = (BuildConfigurationValue) decode(encode(getTargetConfiguration()));
    var refs =
        ImmutableList.<WeakReference<?>>builder()
            .add(
                new WeakReference<>(source),
                new WeakReference<>(source.getOptions()),
                new WeakReference<>(source.getFragments()));
    for (var fragment : source.getFragments().values()) {
      refs.add(new WeakReference<>(fragment));
    }
    return new Forgotten(encode(source), refs.build());
  }

  @Test
  public void decodedConfigurationGraphCanCollectBeforeAFreshReaderRestoresIt() throws Exception {
    var old = forgetDecodedConfiguration();
    for (var ref : old.references()) {
      GcFinalization.awaitClear(ref);
    }
    assertBehavior(getTargetConfiguration(), (BuildConfigurationValue) decode(old.bytes()));
  }

  @Test
  public void unknownClassesWrongMapTypesAndNonNativeEventShapesFailClosed() throws Exception {
    assertThrows(SerializationException.class, () -> encode(String.class));
    var wrong =
        ImmutableSortedMap.<Class<? extends Fragment>, Fragment>orderedBy(
                FragmentClassSet.LEXICAL_FRAGMENT_SORTER)
            .put(
                JavaConfiguration.class,
                getTargetConfiguration()
                    .getFragment(com.google.devtools.build.lib.rules.cpp.CppConfiguration.class))
            .buildOrThrow();
    assertThrows(SerializationException.class, () -> encode(wrong));
    assertThrows(SerializationException.class, () -> encode(ImmutableSortedMap.of("a", "b")));
    assertThrows(SerializationException.class, () -> encode(BuildEventIdUtil.buildFinished()));
    var event = getTargetConfiguration().toBuildEvent();
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                new BuildConfigurationEvent(
                    BuildEventIdUtil.configurationId("different"), event.asStreamProto(null))));
    assertThrows(
        SerializationException.class,
        () -> encode(event.asStreamProto(null).toBuilder().setLastMessage(true).build()));
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();
    assertThrows(
        SerializationException.class,
        () -> encode(event.asStreamProto(null).toBuilder().setUnknownFields(unknown).build()));
  }

  @Test
  public void boundsTruncationAndMissingAdmissionFailBeforePublication() throws Exception {
    byte[] bytes = encode(getTargetConfiguration());
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (var limits :
        ImmutableList.of(
            new SerializationLimits(8, 100000, 128, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 2, 128, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 2, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 128, 1, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 128, 65536, 1000000, 128))) {
      var operation =
          NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits, true);
      assertThrows(SerializationException.class, () -> operation.deserializeMemoized(bytes));
      assertThat(operation.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
    }
    assertThrows(
        SerializationException.class,
        () -> new ObjectCodecs(registry().build()).deserializeMemoized(bytes));
  }
}
