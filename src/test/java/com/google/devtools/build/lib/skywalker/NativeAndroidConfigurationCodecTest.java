// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.InvalidConfigurationException;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ApkSigningMethod;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ConfigurationDistinguisher;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ManifestMergerOrder;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.Options;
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

/** Exact materialized native fields, derived behavior and enclosing-memo list identity. */
@RunWith(JUnit4.class)
public final class NativeAndroidConfigurationCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(20000, 20000, 64, 65536, 100000, 16L << 20);
  private static final ImmutableList<String> BOOLEAN_OPTIONS =
      ImmutableList.of(
          "desugar_for_android",
          "desugar_java8_libs",
          "android_resource_shrinking",
          "experimental_android_resource_cycle_shrinking",
          "experimental_android_resource_path_shortening",
          "experimental_android_resource_name_obfuscation",
          "experimental_android_compress_java_resources",
          "experimental_android_library_exports_manifest_default",
          "android_fixed_resource_neverlinking",
          "internal_persistent_busybox_tools",
          "internal_persistent_multiplex_busybox_tools",
          "internal_persistent_android_dex_desugar",
          "internal_persistent_multiplex_android_dex_desugar",
          "experimental_get_android_java_resources_from_optimized_jar",
          "incompatible_remove_ctx_android_fragment");
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry,
        new NativeBuildOptionsCodec(ImmutableList.of(Options.class), "cd".repeat(32), true));
    NativeAndroidConfigurationCodec.registerWith(registry);
    return registry;
  }

  private NativeAnalysisObjectCodecs.Operation operation(SerializationLimits limits)
      throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits);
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
    return operation(LIMITS).deserializeMemoized(bytes);
  }

  private static BuildOptions options(String... args) throws Exception {
    return BuildOptions.of(ImmutableList.of(Options.class), args);
  }

  private static void set(Options options, String name, Object value) {
    OptionsParser.getOptionDefinitionByName(Options.class, name).setValue(options, value);
  }

  private static void flags(Options options, int flags) {
    for (int index = 0; index < BOOLEAN_OPTIONS.size(); index++) {
      set(options, BOOLEAN_OPTIONS.get(index), (flags & (1 << index)) != 0);
    }
    set(options, "experimental_android_resource_shrinking", false);
  }

  private static void assertNativeBehavior(
      AndroidConfiguration source, AndroidConfiguration restored) {
    assertThat(restored).isNotSameInstanceAs(source);
    assertThat(restored.configurationDistinguisherForSerialization())
        .isSameInstanceAs(source.configurationDistinguisherForSerialization());
    assertThat(restored.incrementalDexingShardsAfterProguard())
        .isEqualTo(source.incrementalDexingShardsAfterProguard());
    assertThat(restored.getDexoptsSupportedInDexSharder())
        .containsExactlyElementsIn(source.getDexoptsSupportedInDexSharder())
        .inOrder();
    assertThat(restored.desugarJava8()).isEqualTo(source.desugarJava8());
    assertThat(restored.desugarJava8Libs()).isEqualTo(source.desugarJava8Libs());
    assertThat(restored.useAndroidResourceShrinking())
        .isEqualTo(source.useAndroidResourceShrinking());
    assertThat(restored.useAndroidResourceCycleShrinking())
        .isEqualTo(source.useAndroidResourceCycleShrinking());
    assertThat(restored.useAndroidResourcePathShortening())
        .isEqualTo(source.useAndroidResourcePathShortening());
    assertThat(restored.useAndroidResourceNameObfuscation())
        .isEqualTo(source.useAndroidResourceNameObfuscation());
    assertThat(restored.getManifestMergerOrder()).isSameInstanceAs(source.getManifestMergerOrder());
    assertThat(restored.getApkSigningMethod()).isSameInstanceAs(source.getApkSigningMethod());
    assertThat(restored.compressJavaResources()).isEqualTo(source.compressJavaResources());
    assertThat(restored.getExportsManifestDefault()).isEqualTo(source.getExportsManifestDefault());
    assertThat(restored.fixedResourceNeverlinking()).isEqualTo(source.fixedResourceNeverlinking());
    assertThat(restored.persistentBusyboxTools()).isEqualTo(source.persistentBusyboxTools());
    assertThat(restored.persistentMultiplexBusyboxTools())
        .isEqualTo(source.persistentMultiplexBusyboxTools());
    assertThat(restored.persistentDexDesugar()).isEqualTo(source.persistentDexDesugar());
    assertThat(restored.persistentMultiplexDexDesugar())
        .isEqualTo(source.persistentMultiplexDexDesugar());
    assertThat(restored.getLegacyMainDexListGenerator())
        .isEqualTo(source.getLegacyMainDexListGenerator());
    assertThat(restored.getOptimizingDexer()).isEqualTo(source.getOptimizingDexer());
    assertThat(restored.getJavaResourcesFromOptimizedJar())
        .isEqualTo(source.getJavaResourcesFromOptimizedJar());
    assertThat(restored.disableAndroidFragmentForSerialization())
        .isEqualTo(source.disableAndroidFragmentForSerialization());
    assertThat(restored.shouldInclude()).isEqualTo(source.shouldInclude());
    assertThat(restored.getOutputDirectoryName()).isEqualTo(source.getOutputDirectoryName());
    assertThat(restored.apkSigningMethodV1()).isEqualTo(source.apkSigningMethodV1());
    assertThat(restored.apkSigningMethodV2()).isEqualTo(source.apkSigningMethodV2());
    assertThat(restored.apkSigningMethodV4()).isEqualTo(source.apkSigningMethodV4());
  }

  @Test
  public void nativeDefaultsAndAllEnumCombinationsRetainDerivedBehavior() throws Exception {
    var defaults = new AndroidConfiguration(options());
    assertNativeBehavior(defaults, (AndroidConfiguration) decode(encode(defaults)));
    for (ConfigurationDistinguisher distinguisher : ConfigurationDistinguisher.values()) {
      for (ManifestMergerOrder merger : ManifestMergerOrder.values()) {
        for (ApkSigningMethod signing : ApkSigningMethod.values()) {
          BuildOptions options = options();
          set(options.get(Options.class), "Android configuration distinguisher", distinguisher);
          set(options.get(Options.class), "android_manifest_merger_order", merger);
          set(options.get(Options.class), "apk_signing_method", signing);
          // Disabled fragments still retain exact raw distinguisher/signing state.
          set(options.get(Options.class), "incompatible_remove_ctx_android_fragment", true);
          var source = new AndroidConfiguration(options);
          var restored = (AndroidConfiguration) decode(encode(source));
          assertNativeBehavior(source, restored);
          assertThat(restored.shouldInclude()).isFalse();
        }
      }
    }
  }

  @Test
  public void eachStoredBooleanAndIntegerBoundarySurvivesNativeConstruction() throws Exception {
    for (int index = -2; index < BOOLEAN_OPTIONS.size(); index++) {
      int mask = index == -2 ? 0 : index == -1 ? 0x7fff : 1 << index;
      if ((mask & 2) != 0) {
        mask |= 1;
      }
      BuildOptions options = options();
      flags(options.get(Options.class), mask);
      set(
          options.get(Options.class),
          "experimental_incremental_dexing_after_proguard",
          index == -2 ? 0 : index == -1 ? Integer.MAX_VALUE : index);
      var source = new AndroidConfiguration(options);
      assertNativeBehavior(source, (AndroidConfiguration) decode(encode(source)));
    }
  }

  @Test
  public void nullableAndSharedLabelsRetainTheirNativeIdentity() throws Exception {
    Label shared = Label.parseCanonicalUnchecked("@tools//dex:tool");
    for (int mask = 0; mask < 4; mask++) {
      BuildOptions options = options();
      set(
          options.get(Options.class),
          "legacy_main_dex_list_generator",
          (mask & 1) != 0 ? shared : null);
      set(options.get(Options.class), "optimizing_dexer", (mask & 2) != 0 ? shared : null);
      var source = new AndroidConfiguration(options);
      var restored = (AndroidConfiguration) decode(encode(source));
      assertNativeBehavior(source, restored);
      if (mask == 3) {
        assertThat(restored.getLegacyMainDexListGenerator())
            .isSameInstanceAs(restored.getOptimizingDexer());
      }
    }
  }

  @Test
  public void storedResourceShrinkingIsNotRecomputedFromLaterOptionChanges() throws Exception {
    BuildOptions options = options();
    set(options.get(Options.class), "android_resource_shrinking", false);
    set(options.get(Options.class), "experimental_android_resource_shrinking", true);
    var source = new AndroidConfiguration(options);
    set(options.get(Options.class), "experimental_android_resource_shrinking", false);
    var restored = (Object[]) decode(encode(new Object[] {options, source}));
    assertThat(((BuildOptions) restored[0]).get(Options.class).getUseAndroidResourceShrinking())
        .isFalse();
    assertThat(
            ((BuildOptions) restored[0])
                .get(Options.class)
                .getUseExperimentalAndroidResourceShrinking())
        .isFalse();
    assertThat(((AndroidConfiguration) restored[1]).useAndroidResourceShrinking()).isTrue();
  }

  @Test
  public void sharedAndEqualDistinctDexoptsKeepOptionsAndFragmentOccurrencesInEitherOrder()
      throws Exception {
    BuildOptions options = options();
    var shared = ImmutableList.of("--first", "--second");
    var distinct = ImmutableList.copyOf(new ArrayList<>(shared));
    set(options.get(Options.class), "dexopts_supported_in_dexsharder", shared);
    var first = new AndroidConfiguration(options);
    var second = new AndroidConfiguration(options);
    set(options.get(Options.class), "dexopts_supported_in_dexsharder", distinct);
    var third = new AndroidConfiguration(options);
    assertThat(first.getDexoptsSupportedInDexSharder()).isSameInstanceAs(shared);
    assertThat(third.getDexoptsSupportedInDexSharder()).isNotSameInstanceAs(shared);
    for (boolean optionsFirst : new boolean[] {true, false}) {
      Object[] input =
          optionsFirst
              ? new Object[] {options, first, second, third, first}
              : new Object[] {first, second, third, first, options};
      var restored = (Object[]) decode(encode(input));
      int start = optionsFirst ? 1 : 0;
      var build = (BuildOptions) restored[optionsFirst ? 0 : 4];
      var a = (AndroidConfiguration) restored[start];
      var b = (AndroidConfiguration) restored[start + 1];
      var c = (AndroidConfiguration) restored[start + 2];
      assertThat(a).isNotSameInstanceAs(b);
      assertThat(a).isSameInstanceAs(restored[start + 3]);
      assertThat(a.getDexoptsSupportedInDexSharder())
          .isSameInstanceAs(b.getDexoptsSupportedInDexSharder());
      assertThat(a.getDexoptsSupportedInDexSharder())
          .isNotSameInstanceAs(c.getDexoptsSupportedInDexSharder());
      assertThat(c.getDexoptsSupportedInDexSharder())
          .isSameInstanceAs(build.get(Options.class).getDexoptsSupportedInDexSharder());
    }
  }

  @Test
  public void mutableOptionListRemainsDistinctFromNativeImmutableSnapshot() throws Exception {
    BuildOptions options = options();
    var mutable = new ArrayList<>(ImmutableList.of("--old"));
    set(options.get(Options.class), "dexopts_supported_in_dexsharder", mutable);
    var fragment = new AndroidConfiguration(options);
    mutable.set(0, "--new");
    var restored = (Object[]) decode(encode(new Object[] {options, fragment}));
    var nativeOptions = ((BuildOptions) restored[0]).get(Options.class);
    var value = (AndroidConfiguration) restored[1];
    assertThat(nativeOptions.getDexoptsSupportedInDexSharder()).containsExactly("--new");
    assertThat(value.getDexoptsSupportedInDexSharder()).containsExactly("--old");
    assertThat(value.getDexoptsSupportedInDexSharder())
        .isNotSameInstanceAs(nativeOptions.getDexoptsSupportedInDexSharder());
  }

  private record Forgotten(
      byte[] bytes,
      WeakReference<AndroidConfiguration> fragment,
      WeakReference<ImmutableList<String>> list,
      WeakReference<Options> options,
      WeakReference<BuildOptions> buildOptions) {}

  private Forgotten forget() throws Exception {
    BuildOptions options = options("--dexopts_supported_in_dexsharder=--detach,--second");
    var fragment = new AndroidConfiguration(options);
    return new Forgotten(
        encode(new Object[] {options, fragment}),
        new WeakReference<>(fragment),
        new WeakReference<>(fragment.getDexoptsSupportedInDexSharder()),
        new WeakReference<>(options.get(Options.class)),
        new WeakReference<>(options));
  }

  @Test
  public void freshReaderRestoresAfterOriginalFragmentOptionsAndListAreCollected()
      throws Exception {
    Forgotten original = forget();
    GcFinalization.awaitClear(original.fragment());
    GcFinalization.awaitClear(original.list());
    GcFinalization.awaitClear(original.options());
    GcFinalization.awaitClear(original.buildOptions());
    var restored = (Object[]) decode(original.bytes());
    assertThat(((AndroidConfiguration) restored[1]).getDexoptsSupportedInDexSharder())
        .containsExactly("--detach", "--second")
        .inOrder();
  }

  private record Wire(
      int distinguisher,
      int merger,
      int signing,
      int shards,
      int flags,
      Object dexopts,
      Object mainDex,
      Object dexer) {}

  private byte[] malformed(Wire wire) throws Exception {
    var registry =
        registry()
            .add(
                new ObjectCodec<AndroidConfiguration>() {
                  @Override
                  public Class<AndroidConfiguration> getEncodedClass() {
                    return AndroidConfiguration.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, AndroidConfiguration value, CodedOutputStream out)
                      throws SerializationException, IOException {
                    out.writeUInt32NoTag(wire.distinguisher());
                    out.writeUInt32NoTag(wire.merger());
                    out.writeUInt32NoTag(wire.signing());
                    out.writeUInt32NoTag(wire.shards());
                    out.writeUInt32NoTag(wire.flags());
                    c.serialize(wire.dexopts(), out);
                    c.serialize(wire.mainDex(), out);
                    c.serialize(wire.dexer(), out);
                  }

                  @Override
                  public AndroidConfiguration deserialize(
                      DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    return encode(registry, new AndroidConfiguration(options()));
  }

  @Test
  public void unknownEnumsFlagsInvalidNativeCombinationsAndWrongFieldTypesFailClosed()
      throws Exception {
    var strings = ImmutableList.of("--flag");
    for (Wire wire :
        ImmutableList.of(
            new Wire(2, 0, 0, 0, 0, strings, null, null),
            new Wire(0, 3, 0, 0, 0, strings, null, null),
            new Wire(0, 0, 4, 0, 0, strings, null, null),
            new Wire(0, 0, 0, -1, 0, strings, null, null),
            new Wire(0, 0, 0, 0, 1 << 15, strings, null, null),
            new Wire(0, 0, 0, 0, 2, strings, null, null),
            new Wire(0, 0, 0, 0, 0, null, null, null),
            new Wire(0, 0, 0, 0, 0, "wrong list", null, null),
            new Wire(
                0,
                0,
                0,
                0,
                0,
                ImmutableList.of(Label.parseCanonicalUnchecked("//pkg:wrong")),
                null,
                null),
            new Wire(0, 0, 0, 0, 0, strings, "wrong label", null),
            new Wire(0, 0, 0, 0, 0, strings, null, "wrong label"))) {
      assertThrows(SerializationException.class, () -> decode(malformed(wire)));
    }
  }

  @Test
  public void nativeConstructorRestrictionsAndUnsupportedSubclassStayExplicit() throws Exception {
    assertThrows(
        InvalidConfigurationException.class,
        () ->
            new AndroidConfiguration(
                options("--experimental_incremental_dexing_after_proguard=-1")));
    assertThrows(
        InvalidConfigurationException.class,
        () -> new AndroidConfiguration(options("--nodesugar_for_android", "--desugar_java8_libs")));
    var subclass = new AndroidConfiguration(options()) {};
    assertThrows(SerializationException.class, () -> encode(subclass));
  }

  @Test
  public void truncationTrailingInputAndAllStructuralLimitsFailWithoutPublication()
      throws Exception {
    BuildOptions options = options();
    var source = new AndroidConfiguration(options);
    byte[] bytes = encode(new Object[] {options, source, source});
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (SerializationLimits limit :
        ImmutableList.of(
            new SerializationLimits(3, 20000, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(20000, 2, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(20000, 20000, 2, 65536, 100000, 16L << 20),
            new SerializationLimits(20000, 20000, 64, 1, 100000, 16L << 20),
            new SerializationLimits(20000, 20000, 64, 65536, 100000, 100))) {
      var operation = operation(limit);
      assertThrows(SerializationException.class, () -> operation.deserializeMemoized(bytes));
      assertThat(operation.snapshot().allocationBytes()).isAtMost(limit.maxAllocationBytes());
      assertThat(operation.snapshot().objects()).isAtMost(limit.maxObjects());
    }
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(SerializationException.class, () -> unbounded.deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoizedToStream(source, new ByteArrayOutputStream(), 256));
  }
}
