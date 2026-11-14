// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.apple.AppleCommandLineOptions;
import com.google.devtools.build.lib.rules.apple.AppleConfiguration;
import com.google.devtools.build.lib.rules.apple.AppleConfiguration.AppleCpus;
import com.google.devtools.build.lib.rules.apple.DottedVersion;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.common.options.OptionsParser;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Observed CPU defaults, version occurrences and native option-based equality remain exact. */
@RunWith(JUnit4.class)
public final class NativeAppleConfigurationCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(30000, 30000, 64, 65536, 100000, 16L << 20);
  private static final ImmutableList<String> CPU_OPTIONS =
      ImmutableList.of(
          "ios_multi_cpus", "visionos_cpus", "watchos_cpus", "tvos_cpus", "macos_cpus");
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry,
        new NativeBuildOptionsCodec(
            ImmutableList.of(AppleCommandLineOptions.class), "ef".repeat(32), true));
    NativeAppleConfigurationCodec.registerWith(registry);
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
    return BuildOptions.of(ImmutableList.of(AppleCommandLineOptions.class), args);
  }

  private static void set(AppleCommandLineOptions options, String name, Object value) {
    OptionsParser.getOptionDefinitionByName(AppleCommandLineOptions.class, name)
        .setValue(options, value);
  }

  private static void assertVersion(DottedVersion source, DottedVersion restored) {
    if (source == null) {
      assertThat(restored).isNull();
      return;
    }
    assertThat(restored).isEqualTo(source);
    assertThat(restored.toString()).isEqualTo(source.toString());
    assertThat(restored.numComponents()).isEqualTo(source.numComponents());
    assertThat(restored.hasAlphabeticCharacters()).isEqualTo(source.hasAlphabeticCharacters());
    assertThat(restored.hashCode()).isEqualTo(source.hashCode());
    for (int count : new int[] {1, 2, 4, 6}) {
      assertThat(restored.toStringWithComponents(count))
          .isEqualTo(source.toStringWithComponents(count));
      assertThat(restored.toStringWithMinimumComponents(count))
          .isEqualTo(source.toStringWithMinimumComponents(count));
    }
  }

  private static void assertBehavior(AppleConfiguration source, AppleConfiguration restored)
      throws Exception {
    assertThat(restored).isNotSameInstanceAs(source);
    assertThat(restored).isEqualTo(source);
    assertThat(restored.hashCode()).isEqualTo(source.hashCode());
    assertThat(restored.getOptions()).isEqualTo(source.getOptions());
    assertThat(restored.getApplePlatformType()).isEqualTo(source.getApplePlatformType());
    assertThat(restored.getXcodeConfigLabel()).isEqualTo(source.getXcodeConfigLabel());
    assertThat(restored.appleCpusForSerialization()).isEqualTo(source.appleCpusForSerialization());
    assertThat(restored.getAppleCpusForStarlark()).isEqualTo(source.getAppleCpusForStarlark());
    assertThat(restored.getXcodeVersionFlag()).isEqualTo(source.getXcodeVersionFlag());
    assertVersion(source.iosMinimumOsFlag(), restored.iosMinimumOsFlag());
    assertVersion(source.macOsMinimumOsFlag(), restored.macOsMinimumOsFlag());
    assertVersion(source.tvOsMinimumOsFlag(), restored.tvOsMinimumOsFlag());
    assertVersion(source.watchOsMinimumOsFlag(), restored.watchOsMinimumOsFlag());
    assertThat(restored.shouldPreferMutualXcode()).isEqualTo(source.shouldPreferMutualXcode());
    assertThat(restored.includeXcodeExecRequirementsFlag())
        .isEqualTo(source.includeXcodeExecRequirementsFlag());
    assertThat(restored.disableAppleFragmentForSerialization())
        .isEqualTo(source.disableAppleFragmentForSerialization());
    assertThat(restored.shouldInclude()).isEqualTo(source.shouldInclude());
  }

  @Test
  public void defaultAndAllRawFlagStatesPreserveNullableVersionsAndNativeBehavior()
      throws Exception {
    var defaults = new AppleConfiguration(options());
    assertBehavior(defaults, (AppleConfiguration) decode(encode(defaults)));
    for (int mask = 0; mask < 8; mask++) {
      BuildOptions options =
          options(
              "--xcode_version=15.0-build",
              "--ios_minimum_os=1.0.0",
              "--macos_minimum_os=2.1beta3",
              "--tvos_minimum_os=3.internal",
              "--watchos_minimum_os=04.02");
      set(
          options.get(AppleCommandLineOptions.class),
          "experimental_prefer_mutual_xcode",
          (mask & 1) != 0);
      set(
          options.get(AppleCommandLineOptions.class),
          "experimental_include_xcode_execution_requirements",
          (mask & 2) != 0);
      set(
          options.get(AppleCommandLineOptions.class),
          "incompatible_remove_ctx_apple_fragment",
          (mask & 4) != 0);
      var source = new AppleConfiguration(options);
      assertBehavior(source, (AppleConfiguration) decode(encode(source)));
    }
  }

  @Test
  public void capturedCpuDefaultsAndFlagsDoNotRecomputeFromChangedOptionsOrHost() throws Exception {
    BuildOptions options = options();
    var source = new AppleConfiguration(options);
    AppleCpus captured = source.appleCpusForSerialization();
    for (String field : CPU_OPTIONS) {
      set(options.get(AppleCommandLineOptions.class), field, ImmutableList.of("changed_cpu"));
    }
    set(options.get(AppleCommandLineOptions.class), "apple_split_cpu", "device_changed");
    set(options.get(AppleCommandLineOptions.class), "apple_platform_type", "ios");
    set(options.get(AppleCommandLineOptions.class), "xcode_version", "changed-version");
    var restored = (Object[]) decode(encode(new Object[] {options, source}));
    var fragment = (AppleConfiguration) restored[1];
    assertThat(fragment.getOptions())
        .isSameInstanceAs(((BuildOptions) restored[0]).get(AppleCommandLineOptions.class));
    assertThat(fragment.appleCpusForSerialization()).isEqualTo(captured);
    assertThat(fragment.getApplePlatformType()).isEqualTo(source.getApplePlatformType());
    assertThat(fragment.getXcodeVersionFlag()).isEqualTo(source.getXcodeVersionFlag());
    assertThat(fragment.getSingleArchitecture()).isEqualTo(source.getSingleArchitecture());
    assertThat(fragment.getSingleArchPlatform()).isSameInstanceAs(source.getSingleArchPlatform());
    assertThat(fragment.getOptions().getAppleSplitCpu()).isEqualTo("device_changed");
  }

  @Test
  public void nativePlatformCpuSelectionAndPrefixStrippingSurvive() throws Exception {
    for (String[] sample :
        new String[][] {
          {"ios", "sim_arm64"}, {"ios", "arm64"}, {"visionos", "sim_arm64"},
          {"watchos", "device_arm64"}, {"tvos", "sim_arm64"}, {"macos", "arm64"},
          {"catalyst", "x86_64"}
        }) {
      var source =
          new AppleConfiguration(
              options("--apple_platform_type=" + sample[0], "--apple_split_cpu=" + sample[1]));
      var restored = (AppleConfiguration) decode(encode(source));
      assertBehavior(source, restored);
      assertThat(restored.getSingleArchitecture()).isEqualTo(source.getSingleArchitecture());
      assertThat(restored.getSingleArchPlatform()).isSameInstanceAs(source.getSingleArchPlatform());
    }
    // Native constructors accept future platform/CPU spellings, even if a derived getter rejects.
    var unknown =
        new AppleConfiguration(options("--apple_platform_type=future", "--apple_split_cpu="));
    var restored = (AppleConfiguration) decode(encode(unknown));
    assertBehavior(unknown, restored);
    assertThrows(IllegalArgumentException.class, restored::getSingleArchitecture);
  }

  private static Object[] aliasPage() throws Exception {
    BuildOptions options = options("--apple_platform_type=ios");
    var nativeOptions = options.get(AppleCommandLineOptions.class);
    var sharedCpus = ImmutableList.of("sim_arm64", "arm64");
    var distinctCpus = ImmutableList.copyOf(new ArrayList<>(sharedCpus));
    for (String field : CPU_OPTIONS) {
      set(nativeOptions, field, sharedCpus);
    }
    DottedVersion shared = DottedVersion.fromString("13.00.0beta2");
    DottedVersion equal = DottedVersion.fromString("13.00.0beta2");
    var sharedOption = DottedVersion.option(shared);
    var distinctOption = DottedVersion.option(shared);
    set(nativeOptions, "ios_minimum_os", sharedOption);
    set(nativeOptions, "macos_minimum_os", sharedOption);
    set(nativeOptions, "tvos_minimum_os", distinctOption);
    set(nativeOptions, "watchos_minimum_os", DottedVersion.option(equal));
    var first = new AppleConfiguration(options);
    var second = new AppleConfiguration(options);
    set(nativeOptions, "ios_minimum_os", DottedVersion.option(DottedVersion.fromString("17.0")));
    set(nativeOptions, "macos_cpus", distinctCpus);
    var third = new AppleConfiguration(options);
    return new Object[] {
      options,
      first,
      second,
      third,
      first,
      sharedCpus,
      distinctCpus,
      shared,
      equal,
      sharedOption,
      distinctOption
    };
  }

  private static void assertAliases(Object[] page) throws Exception {
    var build = (BuildOptions) page[0];
    var a = (AppleConfiguration) page[1];
    var b = (AppleConfiguration) page[2];
    var c = (AppleConfiguration) page[3];
    var options = build.get(AppleCommandLineOptions.class);
    assertThat(a).isSameInstanceAs(page[4]);
    assertThat(a).isNotSameInstanceAs(b);
    assertThat(a).isNotSameInstanceAs(c);
    // Native equality is options-only, while these stored CPU/version snapshots differ.
    assertThat(a).isEqualTo(c);
    assertThat(a.getOptions()).isSameInstanceAs(options);
    assertThat(c.getOptions()).isSameInstanceAs(options);
    assertThat(a.appleCpusForSerialization()).isEqualTo(b.appleCpusForSerialization());
    assertThat(a.appleCpusForSerialization()).isNotSameInstanceAs(b.appleCpusForSerialization());
    assertThat(a.appleCpusForSerialization().iosMultiCpus()).isSameInstanceAs(page[5]);
    assertThat(a.appleCpusForSerialization().visionosCpus()).isSameInstanceAs(page[5]);
    assertThat(a.appleCpusForSerialization().watchosCpus()).isSameInstanceAs(page[5]);
    assertThat(a.appleCpusForSerialization().tvosCpus()).isSameInstanceAs(page[5]);
    assertThat(a.appleCpusForSerialization().macosCpus()).isSameInstanceAs(page[5]);
    assertThat(c.appleCpusForSerialization().macosCpus()).isSameInstanceAs(page[6]);
    assertThat(page[5]).isEqualTo(page[6]);
    assertThat(page[5]).isNotSameInstanceAs(page[6]);
    assertThat(options.getMacosCpus()).isSameInstanceAs(page[6]);
    assertThat(a.iosMinimumOsFlag()).isSameInstanceAs(page[7]);
    assertThat(a.macOsMinimumOsFlag()).isSameInstanceAs(page[7]);
    assertThat(a.tvOsMinimumOsFlag()).isSameInstanceAs(page[7]);
    assertThat(a.watchOsMinimumOsFlag()).isSameInstanceAs(page[8]);
    assertThat(page[7]).isEqualTo(page[8]);
    assertThat(page[7]).isNotSameInstanceAs(page[8]);
    assertThat(options.getMacosMinimumOs()).isSameInstanceAs(page[9]);
    assertThat(options.getTvosMinimumOs()).isSameInstanceAs(page[10]);
    assertThat(page[9]).isNotSameInstanceAs(page[10]);
    assertThat(((DottedVersion.Option) page[9]).get()).isSameInstanceAs(page[7]);
    assertThat(((DottedVersion.Option) page[10]).get()).isSameInstanceAs(page[7]);
    assertThat(c.iosMinimumOsFlag()).isSameInstanceAs(options.getIosMinimumOs().get());
    assertThat(c.iosMinimumOsFlag().toString()).isEqualTo("17.0");
  }

  @Test
  public void optionsCpuListsAndVersionAliasesPreserveSharedAndDistinctSnapshots()
      throws Exception {
    Object[] source = aliasPage();
    assertAliases(source);
    byte[] bytes = encode(source);
    for (int attempt = 0; attempt < 3; attempt++) {
      assertAliases((Object[]) decode(bytes));
    }
    var reverse = (Object[]) decode(encode(new Object[] {source[7], source[1], source[0]}));
    var version = (DottedVersion) reverse[0];
    var fragment = (AppleConfiguration) reverse[1];
    var options = ((BuildOptions) reverse[2]).get(AppleCommandLineOptions.class);
    assertThat(fragment.iosMinimumOsFlag()).isSameInstanceAs(version);
    assertThat(fragment.macOsMinimumOsFlag()).isSameInstanceAs(options.getMacosMinimumOs().get());
  }

  @Test
  public void standaloneCpuRecordSharesMemoAndMutableOptionListsRemainCopied() throws Exception {
    BuildOptions options = options();
    var mutable = new ArrayList<>(ImmutableList.of("arm64", "x86_64"));
    set(options.get(AppleCommandLineOptions.class), "macos_cpus", mutable);
    var source = new AppleConfiguration(options);
    mutable.set(0, "changed");
    var restored =
        (Object[])
            decode(encode(new Object[] {source.appleCpusForSerialization(), source, options}));
    var cpus = (AppleCpus) restored[0];
    var fragment = (AppleConfiguration) restored[1];
    var nativeOptions = ((BuildOptions) restored[2]).get(AppleCommandLineOptions.class);
    assertThat(cpus).isSameInstanceAs(fragment.appleCpusForSerialization());
    assertThat(cpus.macosCpus()).containsExactly("arm64", "x86_64").inOrder();
    assertThat(nativeOptions.getMacosCpus()).containsExactly("changed", "x86_64").inOrder();
    assertThat(cpus.macosCpus()).isNotSameInstanceAs(nativeOptions.getMacosCpus());
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private Forgotten forget() throws Exception {
    Object[] page = aliasPage();
    var references = ImmutableList.<WeakReference<Object>>builder();
    for (Object value : page) {
      references.add(new WeakReference<>(value));
    }
    references.add(new WeakReference<>(((AppleConfiguration) page[1]).appleCpusForSerialization()));
    references.add(new WeakReference<>(((AppleConfiguration) page[1]).getOptions()));
    return new Forgotten(encode(page), references.build());
  }

  @Test
  public void freshReaderRestoresAfterOriginalFragmentsCpuRecordsVersionsAndOptionsAreCollected()
      throws Exception {
    Forgotten original = forget();
    for (var reference : original.originals()) {
      GcFinalization.awaitClear(reference);
    }
    assertAliases((Object[]) decode(original.bytes()));
  }

  @Test
  public void cpuDefaultsReplaceEmptyOrNullOptionsButNoDecoderDefaultIsNeeded() throws Exception {
    BuildOptions options = options();
    for (String field : CPU_OPTIONS) {
      set(options.get(AppleCommandLineOptions.class), field, null);
    }
    var source = new AppleConfiguration(options);
    var restored = (AppleConfiguration) decode(encode(source));
    assertBehavior(source, restored);
    assertThat(restored.getOptions().getIosMultiCpus()).isNull();
    for (ImmutableList<String> list :
        ImmutableList.of(
            restored.appleCpusForSerialization().iosMultiCpus(),
            restored.appleCpusForSerialization().visionosCpus(),
            restored.appleCpusForSerialization().watchosCpus(),
            restored.appleCpusForSerialization().tvosCpus(),
            restored.appleCpusForSerialization().macosCpus())) {
      assertThat(list).isNotEmpty();
    }
  }

  @Test
  public void unsupportedFragmentAndCpuImplementationsAndEmptySnapshotFailExplicitly()
      throws Exception {
    assertThrows(SerializationException.class, () -> encode(new AppleConfiguration(options()) {}));
    var one = ImmutableList.of("arm64");
    AppleCpus unknown =
        new AppleCpus() {
          @Override
          public String appleSplitCpu() {
            return "";
          }

          @Override
          public ImmutableList<String> iosMultiCpus() {
            return one;
          }

          @Override
          public ImmutableList<String> visionosCpus() {
            return one;
          }

          @Override
          public ImmutableList<String> watchosCpus() {
            return one;
          }

          @Override
          public ImmutableList<String> tvosCpus() {
            return one;
          }

          @Override
          public ImmutableList<String> macosCpus() {
            return one;
          }
        };
    assertThrows(SerializationException.class, () -> encode(unknown));
    assertThrows(
        SerializationException.class,
        () -> encode(AppleCpus.fromSerialization("", ImmutableList.of(), one, one, one, one)));
  }

  @Test
  public void malformedFragmentFieldsFlagsAndCpuListsFailBeforePublication() throws Exception {
    var source = new AppleConfiguration(options());
    for (int wrongField = 0; wrongField <= 9; wrongField++) {
      int field = wrongField;
      var bad =
          registry()
              .add(
                  new ObjectCodec<AppleConfiguration>() {
                    @Override
                    public Class<AppleConfiguration> getEncodedClass() {
                      return AppleConfiguration.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, AppleConfiguration value, CodedOutputStream out)
                        throws SerializationException, IOException {
                      Object[] fields = {
                        value.getApplePlatformType(),
                        value.getXcodeConfigLabel(),
                        value.getOptions(),
                        value.appleCpusForSerialization(),
                        null,
                        null,
                        null,
                        null,
                        null
                      };
                      for (int i = 0; i < fields.length; i++) {
                        c.serialize(
                            i == field
                                ? (i == 0 || i == 4
                                    ? Label.parseCanonicalUnchecked("//wrong:type")
                                    : "wrong-type")
                                : fields[i],
                            out);
                      }
                      out.writeUInt32NoTag(field == 9 ? 8 : 0);
                    }

                    @Override
                    public AppleConfiguration deserialize(
                        DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(SerializationException.class, () -> decode(encode(bad, source)));
    }
    for (Object invalidList :
        ImmutableList.of(
            ImmutableList.of(), ImmutableList.of(Label.parseCanonicalUnchecked("//wrong:type")))) {
      var bad =
          registry()
              .add(
                  new ObjectCodec<AppleCpus>() {
                    @Override
                    public Class<AppleCpus> getEncodedClass() {
                      return AppleCpus.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, AppleCpus value, CodedOutputStream out)
                        throws SerializationException, IOException {
                      c.serialize(value.appleSplitCpu(), out);
                      c.serialize(invalidList, out);
                      c.serialize(value.visionosCpus(), out);
                      c.serialize(value.watchosCpus(), out);
                      c.serialize(value.tvosCpus(), out);
                      c.serialize(value.macosCpus(), out);
                    }

                    @Override
                    public AppleCpus deserialize(DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(
          SerializationException.class,
          () -> decode(encode(bad, source.appleCpusForSerialization())));
    }
  }

  @Test
  public void truncationTrailingBytesAndStructuralAdmissionRejectWithoutPublishing()
      throws Exception {
    byte[] bytes = encode(aliasPage());
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(3, 30000, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(30000, 2, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(30000, 30000, 2, 65536, 100000, 16L << 20),
            new SerializationLimits(30000, 30000, 64, 1, 100000, 16L << 20),
            new SerializationLimits(30000, 30000, 64, 65536, 100000, 100))) {
      var operation = NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits);
      assertThrows(SerializationException.class, () -> operation.deserializeMemoized(bytes));
      assertThat(operation.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
      assertThat(operation.snapshot().objects()).isAtMost(limits.maxObjects());
    }
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(SerializationException.class, () -> unbounded.deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoized(new AppleConfiguration(options())));
  }
}
