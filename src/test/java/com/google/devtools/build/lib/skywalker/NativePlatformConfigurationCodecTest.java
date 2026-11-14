// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.PlatformConfiguration;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.events.EventCollector;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.util.RegexFilter;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.common.options.OptionDefinition;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native platform behavior and exact options/list/filter occurrences in one bounded memo. */
@RunWith(JUnit4.class)
public final class NativePlatformConfigurationCodecTest {
  private static final ImmutableList<Class<? extends FragmentOptions>> CLASSES =
      ImmutableList.of(CoreOptions.class, PlatformOptions.class);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 100000, 16L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(CLASSES, "d".repeat(64), true));
    NativePlatformConfigurationCodec.registerWith(registry);
    return registry;
  }

  private byte[] encode(Object value) throws SerializationException {
    return encode(registry(), value);
  }

  private byte[] encode(ObjectCodecRegistry.Builder registry, Object value)
      throws SerializationException {
    var out = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS)
        .serializeMemoizedToStream(value, out, 256);
    return out.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS)
        .deserializeMemoized(bytes);
  }

  private static BuildOptions options(String... args) throws Exception {
    return BuildOptions.of(CLASSES, args);
  }

  private static void set(PlatformOptions options, String name, Object value) {
    OptionDefinition.getOptionDefinitions(PlatformOptions.class).stream()
        .filter(field -> field.getOptionName().equals(name))
        .findFirst()
        .orElseThrow()
        .setValue(options, value);
  }

  @Test
  public void nativeDefaultsExplicitTargetsAndDebugDecisionsSurvive() throws Exception {
    for (BuildOptions options :
        ImmutableList.of(
            options(),
            options(
                "--host_platform=//platform:host",
                "--platforms=//platform:target",
                "--extra_execution_platforms=//exec:a,//exec:b",
                "--extra_toolchains=//toolchain:a,//toolchain:b,//toolchain:a",
                "--toolchain_resolution_debug=//yes:.*,-//yes:excluded"))) {
      var source = new PlatformConfiguration(options);
      var restored = (PlatformConfiguration) decode(encode(source));
      assertThat(restored).isNotSameInstanceAs(source);
      assertThat(restored.getHostPlatform()).isEqualTo(source.getHostPlatform());
      assertThat(restored.getTargetPlatform()).isEqualTo(source.getTargetPlatform());
      assertThat(restored.getTargetPlatforms()).isEqualTo(source.getTargetPlatforms());
      assertThat(restored.getExtraExecutionPlatforms())
          .isEqualTo(source.getExtraExecutionPlatforms());
      assertThat(restored.getExtraToolchains()).isEqualTo(source.getExtraToolchains());
      assertThat(restored.toolchainResolutionDebugFilterForSerialization().serializationData())
          .isEqualTo(source.toolchainResolutionDebugFilterForSerialization().serializationData());
      for (String label : List.of("//yes:included", "//yes:excluded", "//no:target")) {
        assertThat(restored.debugToolchainResolution(Label.parseCanonicalUnchecked(label)))
            .isEqualTo(source.debugToolchainResolution(Label.parseCanonicalUnchecked(label)));
      }
      assertThat(restored.debugToolchainResolution(ImmutableList.of()))
          .isEqualTo(source.debugToolchainResolution(ImmutableList.of()));
    }
  }

  @Test
  public void storedTargetAndNativeWarningDoNotRecomputeFromLaterOptions() throws Exception {
    BuildOptions options = options("--host_platform=//platform:old");
    var source = new PlatformConfiguration(options);
    options
        .get(PlatformOptions.class)
        .setHostPlatform(Label.parseCanonicalUnchecked("//platform:new"));
    options
        .get(PlatformOptions.class)
        .setPlatforms(
            ImmutableList.of(
                Label.parseCanonicalUnchecked("//platform:first"),
                Label.parseCanonicalUnchecked("//platform:second")));
    var restored = (PlatformConfiguration) decode(encode(source));
    assertThat(restored.getHostPlatform())
        .isEqualTo(Label.parseCanonicalUnchecked("//platform:old"));
    assertThat(restored.getTargetPlatform()).isSameInstanceAs(restored.getHostPlatform());
    var expected = new EventCollector();
    var actual = new EventCollector();
    source.reportInvalidOptions(expected, options);
    restored.reportInvalidOptions(actual, options);
    assertThat(actual.count()).isEqualTo(1);
    assertThat(actual.iterator().next().getMessage())
        .isEqualTo(expected.iterator().next().getMessage());
  }

  private static Object[] aliasPage() throws Exception {
    BuildOptions options = options("--host_platform=//platform:first");
    PlatformOptions platform = options.get(PlatformOptions.class);
    var sharedList = ImmutableList.of("//shared:first", "//shared:second");
    var distinctList = ImmutableList.copyOf(new ArrayList<>(sharedList));
    var sharedFilter = new RegexFilter.RegexFilterConverter().convert("//yes:.*,-//yes:excluded");
    var distinctFilter = RegexFilter.fromSerializationData(sharedFilter.serializationData());
    set(platform, "extra_execution_platforms", sharedList);
    platform.setExtraToolchains(sharedList);
    set(platform, "toolchain_resolution_debug", sharedFilter);
    options.get(CoreOptions.class).setInstrumentationFilter(sharedFilter);
    var first = new PlatformConfiguration(options);
    set(platform, "extra_execution_platforms", distinctList);
    platform.setExtraToolchains(distinctList);
    set(platform, "toolchain_resolution_debug", distinctFilter);
    platform.setHostPlatform(Label.parseCanonicalUnchecked("//platform:second"));
    platform.setPlatforms(ImmutableList.of(Label.parseCanonicalUnchecked("//platform:target")));
    var second = new PlatformConfiguration(options);
    return new Object[] {
      options, first, second, sharedList, distinctList, sharedFilter, distinctFilter
    };
  }

  private static void assertAliases(Object[] page) {
    var options = (BuildOptions) page[0];
    var first = (PlatformConfiguration) page[1];
    var second = (PlatformConfiguration) page[2];
    assertThat(page[3]).isEqualTo(page[4]);
    assertThat(page[3]).isNotSameInstanceAs(page[4]);
    assertThat(page[5]).isEqualTo(page[6]);
    assertThat(page[5]).isNotSameInstanceAs(page[6]);
    assertThat(first.getExtraExecutionPlatforms()).isSameInstanceAs(page[3]);
    assertThat(first.getExtraToolchains()).isSameInstanceAs(page[3]);
    assertThat(second.getExtraExecutionPlatforms()).isSameInstanceAs(page[4]);
    assertThat(second.getExtraToolchains()).isSameInstanceAs(page[4]);
    assertThat(options.get(PlatformOptions.class).getExtraExecutionPlatforms())
        .isSameInstanceAs(page[4]);
    assertThat(options.get(PlatformOptions.class).getExtraToolchains()).isSameInstanceAs(page[4]);
    assertThat(first.toolchainResolutionDebugFilterForSerialization()).isSameInstanceAs(page[5]);
    assertThat(options.get(CoreOptions.class).getInstrumentationFilter()).isSameInstanceAs(page[5]);
    assertThat(second.toolchainResolutionDebugFilterForSerialization()).isSameInstanceAs(page[6]);
    assertThat(options.get(PlatformOptions.class).getToolchainResolutionDebug())
        .isSameInstanceAs(page[6]);
    assertThat(first.getHostPlatform())
        .isEqualTo(Label.parseCanonicalUnchecked("//platform:first"));
    assertThat(first.getTargetPlatform()).isSameInstanceAs(first.getHostPlatform());
    assertThat(second.getHostPlatform())
        .isSameInstanceAs(options.get(PlatformOptions.class).getHostPlatform());
    assertThat(second.getTargetPlatform())
        .isEqualTo(Label.parseCanonicalUnchecked("//platform:target"));
  }

  @Test
  public void sharedDistinctFiltersAndCopiedListsKeepExactOccurrencesAcrossOptions()
      throws Exception {
    Object[] source = aliasPage();
    assertAliases(source);
    byte[] bytes = encode(source);
    for (int repeat = 0; repeat < 3; repeat++) {
      assertAliases((Object[]) decode(bytes));
    }
    // Fragment-first visitation must reuse its filter when the options leaf is decoded later.
    Object[] reverse = (Object[]) decode(encode(new Object[] {source[1], source[0]}));
    assertThat(
            ((PlatformConfiguration) reverse[0]).toolchainResolutionDebugFilterForSerialization())
        .isSameInstanceAs(
            ((BuildOptions) reverse[1]).get(CoreOptions.class).getInstrumentationFilter());
  }

  @Test
  public void mutableNativeOptionListsRemainSeparateFromMaterializedCopies() throws Exception {
    BuildOptions options = options();
    var list = new ArrayList<>(List.of("//exec:one", "//exec:two"));
    set(options.get(PlatformOptions.class), "extra_execution_platforms", list);
    var source = new PlatformConfiguration(options);
    assertThat(source.getExtraExecutionPlatforms()).isNotSameInstanceAs(list);
    Object[] page = (Object[]) decode(encode(new Object[] {options, source}));
    assertThat(((PlatformConfiguration) page[1]).getExtraExecutionPlatforms())
        .isEqualTo(
            ((BuildOptions) page[0]).get(PlatformOptions.class).getExtraExecutionPlatforms());
    assertThat(((PlatformConfiguration) page[1]).getExtraExecutionPlatforms())
        .isNotSameInstanceAs(
            ((BuildOptions) page[0]).get(PlatformOptions.class).getExtraExecutionPlatforms());
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private Forgotten forget() throws Exception {
    Object[] page = aliasPage();
    var refs = ImmutableList.<WeakReference<Object>>builder();
    for (Object value : page) {
      refs.add(new WeakReference<>(value));
    }
    refs.add(new WeakReference<>(((BuildOptions) page[0]).get(PlatformOptions.class)));
    return new Forgotten(encode(page), refs.build());
  }

  @Test
  public void freshReadersRestoreAfterOriginalFragmentsFiltersAndOptionsAreCollected()
      throws Exception {
    Forgotten forgotten = forget();
    for (var ref : forgotten.originals()) {
      GcFinalization.awaitClear(ref);
    }
    for (int repeat = 0; repeat < 3; repeat++) {
      assertAliases((Object[]) decode(forgotten.bytes()));
    }
  }

  @Test
  public void exactRegexInputsOriginalSpellingAndNullPatternsSurviveStandaloneMemo()
      throws Exception {
    for (RegexFilter source :
        ImmutableList.of(
            new RegexFilter.RegexFilterConverter().convert("b.*,a.*,-a/private"),
            new RegexFilter(List.of("b.*", "a.*"), List.of("a/private")),
            RegexFilter.fromSerializationData(new RegexFilter.SerializationData(null, null, "")),
            RegexFilter.fromSerializationData(new RegexFilter.SerializationData("", "", null)))) {
      var page = (Object[]) decode(encode(new Object[] {source, source}));
      var restored = (RegexFilter) page[0];
      assertThat(restored).isSameInstanceAs(page[1]);
      assertThat(restored).isNotSameInstanceAs(source);
      assertThat(restored.serializationData()).isEqualTo(source.serializationData());
      for (String input : List.of("", "abc", "a/private", "bbb", "other")) {
        assertThat(restored.test(input)).isEqualTo(source.test(input));
      }
    }
  }

  @Test
  public void unsupportedNullAndWrongTypedMemoFieldsFailClosed() throws Exception {
    BuildOptions options = options();
    assertThrows(SerializationException.class, () -> encode(new PlatformConfiguration(options) {}));
    options.get(PlatformOptions.class).setHostPlatform(null);
    assertThrows(SerializationException.class, () -> encode(new PlatformConfiguration(options)));
    PlatformConfiguration source = new PlatformConfiguration(options());
    for (int wrongField = 0; wrongField < 5; wrongField++) {
      int index = wrongField;
      var malformed =
          registry()
              .add(
                  new ObjectCodec<PlatformConfiguration>() {
                    @Override
                    public Class<PlatformConfiguration> getEncodedClass() {
                      return PlatformConfiguration.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, PlatformConfiguration value, CodedOutputStream out)
                        throws SerializationException, IOException {
                      Object[] fields = {
                        value.getHostPlatform(),
                        value.getExtraExecutionPlatforms(),
                        value.getTargetPlatform(),
                        value.getExtraToolchains(),
                        value.toolchainResolutionDebugFilterForSerialization()
                      };
                      for (int i = 0; i < fields.length; i++) {
                        c.serialize(i == index ? "wrong-type" : fields[i], out);
                      }
                    }

                    @Override
                    public PlatformConfiguration deserialize(
                        DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(SerializationException.class, () -> decode(encode(malformed, source)));
    }
    byte[] bytes = encode(source);
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
  }

  @Test
  public void invalidRegexSyntaxAndStructuralBoundsRejectBeforeNativeCompilation()
      throws Exception {
    RegexFilter source = new RegexFilter(List.of("valid"), List.of());
    for (String pattern : List.of("(", "[".repeat(40), "x".repeat(2049))) {
      var malformed =
          registry()
              .add(
                  new ObjectCodec<RegexFilter>() {
                    @Override
                    public Class<RegexFilter> getEncodedClass() {
                      return RegexFilter.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, RegexFilter value, CodedOutputStream out)
                        throws IOException {
                      out.writeBoolNoTag(true);
                      out.writeStringNoTag(pattern);
                      out.writeBoolNoTag(false);
                      out.writeBoolNoTag(false);
                    }

                    @Override
                    public RegexFilter deserialize(DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(SerializationException.class, () -> decode(encode(malformed, source)));
    }
  }

  @Test
  public void declaredLimitsAndMandatoryAdmissionHoldForFragmentAndSharedRegex() throws Exception {
    byte[] bytes = encode(aliasPage());
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(100000, 2, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 2, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 65536, 100000, 128))) {
      var op = NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits);
      assertThrows(SerializationException.class, () -> op.deserializeMemoized(bytes));
      assertThat(op.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
    }
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(SerializationException.class, () -> unbounded.deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoized(new PlatformConfiguration(options())));
  }
}
