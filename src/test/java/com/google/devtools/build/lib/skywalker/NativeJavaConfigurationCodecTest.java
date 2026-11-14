// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.base.Optional;
import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptionConverters.StrictDepsMode;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentFactory;
import com.google.devtools.build.lib.analysis.config.FragmentFactory.FragmentKey;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.InvalidConfigurationException;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetOwnerScope;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.JavaClasspathMode;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.NamedLabel;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.OneVersionEnforcementLevel;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.SerializationData;
import com.google.devtools.build.lib.rules.java.JavaOptions;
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

/** Native derivation, raw masked fields, finite fragment owners and occurrence sharing. */
@RunWith(JUnit4.class)
public final class NativeJavaConfigurationCodecTest {
  private static final ImmutableList<Class<? extends FragmentOptions>> CLASSES =
      ImmutableList.of(CoreOptions.class, JavaOptions.class, PlatformOptions.class);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(50000, 30000, 64, 65536, 100000, 16L << 20);
  private static final ImmutableList<String> FLAGS =
      ImmutableList.of(
          "use_ijars",
          "java_header_compilation",
          "java_deps",
          "one_version_enforcement_on_java_tests",
          "experimental_inmemory_jdeps_files",
          "experimental_local_java_optimizations",
          "split_bytecode_optimization_pass",
          "enforce_proguard_file_extension",
          "experimental_run_android_lint_on_java_rules",
          "explicit_java_test_deps",
          "experimental_turbine_annotation_processing",
          "experimental_turbine_output_root_relative_path",
          "experimental_enable_jspecify",
          "incompatible_disallow_java_import_exports");
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(CLASSES, "12".repeat(32), true));
    NativeJavaConfigurationCodec.registerWith(registry);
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

  private static void set(JavaOptions options, String name, Object value) {
    OptionsParser.getOptionDefinitionByName(JavaOptions.class, name).setValue(options, value);
  }

  private static Object[] scalarAndListFields(SerializationData data) {
    return new Object[] {
      data.javaLauncherLabel(),
      data.useIjars(),
      data.useHeaderCompilation(),
      data.generateJavaDeps(),
      data.enforceOneVersion(),
      data.enforceOneVersionOnJavaTests(),
      data.javaClasspath(),
      data.inmemoryJdepsFiles(),
      data.defaultJvmFlags(),
      data.strictJavaDeps(),
      data.fixDepsTool(),
      data.proguardBinary(),
      data.bytecodeOptimizer(),
      data.runLocalJavaOptimizations(),
      data.localJavaOptimizationConfiguration(),
      data.splitBytecodeOptimizationPass(),
      data.bytecodeOptimizationPassActions(),
      data.enforceProguardFileExtension(),
      data.runAndroidLint(),
      data.explicitJavaTestDeps(),
      data.pluginList(),
      data.experimentalTurbineAnnotationProcessing(),
      data.experimentalTurbineCpuReservation(),
      data.experimentalTurbineOutputRootRelativePath(),
      data.experimentalEnableJspecify(),
      data.disallowJavaImportExports()
    };
  }

  private static void assertBehavior(JavaConfiguration source, JavaConfiguration restored) {
    assertThat(restored).isNotSameInstanceAs(source);
    assertThat(scalarAndListFields(restored.serializationData()))
        .asList()
        .containsExactlyElementsIn(Arrays.asList(scalarAndListFields(source.serializationData())))
        .inOrder();
    assertThat(restored.getDefaultJavacFlagsForStarlarkAsList())
        .containsExactlyElementsIn(source.getDefaultJavacFlagsForStarlarkAsList())
        .inOrder();
    var expectedSet = source.serializationData().commandLineJavacFlags();
    var actualSet = restored.serializationData().commandLineJavacFlags();
    assertThat(actualSet.getOrder()).isSameInstanceAs(expectedSet.getOrder());
    assertThat(actualSet.getApproxDepth()).isEqualTo(expectedSet.getApproxDepth());
    assertThat(actualSet.getOwner()).isEqualTo(expectedSet.getOwner());
    assertThat(actualSet.getIndex()).isEqualTo(expectedSet.getIndex());
    assertThat(restored.getStrictJavaDepsName()).isEqualTo(source.getStrictJavaDepsName());
    assertThat(restored.starlarkOneVersionEnforcementLevel())
        .isEqualTo(source.starlarkOneVersionEnforcementLevel());
    assertThat(restored.getBytecodeOptimizerMnemonic())
        .isEqualTo(source.getBytecodeOptimizerMnemonic());
    assertThat(restored.getBytecodeOptimizerLabelForJavaToolchain())
        .isEqualTo(source.getBytecodeOptimizerLabelForJavaToolchain());
    assertThat(restored.getLocalJavaOptimizationConfiguration())
        .isEqualTo(source.getLocalJavaOptimizationConfiguration());
    assertThat(restored.multiReleaseDeployJars()).isTrue();
  }

  @Test
  public void nativeDefaultsEnumsAndDerivedDependencyGenerationSurvive() throws Exception {
    var defaults = new JavaConfiguration(options());
    assertBehavior(defaults, (JavaConfiguration) decode(encode(defaults)));
    for (JavaClasspathMode classpath : JavaClasspathMode.values()) {
      for (OneVersionEnforcementLevel oneVersion : OneVersionEnforcementLevel.values()) {
        for (StrictDepsMode strict : StrictDepsMode.values()) {
          BuildOptions options = options();
          var java = options.get(JavaOptions.class);
          set(java, "experimental_java_classpath", classpath);
          set(java, "experimental_one_version_enforcement", oneVersion);
          set(java, "experimental_strict_java_deps", strict);
          set(java, "java_deps", false);
          var source = new JavaConfiguration(options);
          var restored = (JavaConfiguration) decode(encode(source));
          assertBehavior(source, restored);
          assertThat(restored.getGenerateJavaDeps()).isEqualTo(classpath != JavaClasspathMode.OFF);
        }
      }
    }
  }

  @Test
  public void everyRawFlagAndSignedIntegerBoundaryRetainsNativeStoredState() throws Exception {
    for (int index = -2; index < FLAGS.size(); index++) {
      int bits = index == -2 ? 0 : index == -1 ? 0x3fff : 1 << index;
      BuildOptions options = options("--bytecode_optimizers=Optimizer=//tools:optimizer");
      var java = options.get(JavaOptions.class);
      set(java, "experimental_java_classpath", JavaClasspathMode.OFF);
      for (int flag = 0; flag < FLAGS.size(); flag++) {
        set(java, FLAGS.get(flag), (bits & (1 << flag)) != 0);
      }
      set(
          java,
          "bytecode_optimization_pass_actions",
          index == -2 ? Integer.MIN_VALUE : index == -1 ? Integer.MAX_VALUE : index);
      set(
          java,
          "experimental_turbine_cpu_reservation",
          index == -2 ? Integer.MAX_VALUE : index == -1 ? Integer.MIN_VALUE : -index);
      var source = new JavaConfiguration(options);
      assertBehavior(source, (JavaConfiguration) decode(encode(source)));
    }
  }

  @Test
  public void maskedLocalConfigurationAndNullableLabelsRemainRawSnapshotFields() throws Exception {
    for (boolean enabled : new boolean[] {false, true}) {
      BuildOptions options =
          options(
              "--bytecode_optimizers=Optimizer=//tools:optimizer",
              "--java_launcher=//tools:launcher",
              "--proguard_top=//tools:proguard",
              "--experimental_local_java_optimization_configuration=//tools:local");
      set(options.get(JavaOptions.class), "experimental_local_java_optimizations", enabled);
      var source = new JavaConfiguration(options);
      var restored = (JavaConfiguration) decode(encode(source));
      assertBehavior(source, restored);
      assertThat(restored.serializationData().localJavaOptimizationConfiguration())
          .isEqualTo(Label.parseCanonicalUnchecked("//tools:local"));
      assertThat(restored.getLocalJavaOptimizationConfiguration() != null).isEqualTo(enabled);
    }
    BuildOptions options = options();
    set(options.get(JavaOptions.class), "experimental_fix_deps_tool", null);
    var source = new JavaConfiguration(options);
    assertBehavior(source, (JavaConfiguration) decode(encode(source)));
  }

  @Test
  public void productionFragmentFactoryOwnerAndTokenizedJavacSnapshotRoundTrip() throws Exception {
    BuildOptions options =
        options("--javacopt=-Avalue='two words' -Xlint:all", "--javacopt=unclosed'quote");
    var source =
        (JavaConfiguration) new FragmentFactory().createFragment(options, JavaConfiguration.class);
    var sourceSet = source.serializationData().commandLineJavacFlags();
    assertThat(sourceSet.getOwner()).isInstanceOf(FragmentKey.class);
    var owner = (FragmentKey) sourceSet.getOwner();
    assertThat(owner.fragmentClass()).isSameInstanceAs(JavaConfiguration.class);
    // FragmentFactory has hashed its trimmed BuildOptions key. Mutating that same options leaf
    // afterward violates the native key contract; cached-field divergence is covered using
    // directly constructed fragments below, before any options checksum has been observed.
    var restored = (Object[]) decode(encode(new Object[] {owner, sourceSet, source}));
    var restoredSet = ((JavaConfiguration) restored[2]).serializationData().commandLineJavacFlags();
    assertThat(restoredSet).isSameInstanceAs(restored[1]);
    assertThat(restoredSet.getOwner()).isSameInstanceAs(restored[0]);
    assertBehavior(source, (JavaConfiguration) restored[2]);
    assertThat(((JavaConfiguration) restored[2]).getDefaultJavacFlagsForStarlarkAsList())
        .containsExactly("-Avalue=two words", "-Xlint:all", "unclosed'quote")
        .inOrder();
  }

  private static Object[] aliasPage() throws Exception {
    BuildOptions options = options();
    var java = options.get(JavaOptions.class);
    var strings = ImmutableList.of("-Xms64m", "-Xmx128m");
    var separateStrings = ImmutableList.copyOf(new ArrayList<>(strings));
    var labels =
        ImmutableList.of(
            Label.parseCanonicalUnchecked("//plugins:first"),
            Label.parseCanonicalUnchecked("//plugins:second"));
    var separateLabels = ImmutableList.copyOf(new ArrayList<>(labels));
    set(java, "jvmopt", strings);
    set(java, "plugin", labels);
    var first = new JavaConfiguration(options);
    var second = new JavaConfiguration(options);
    set(java, "jvmopt", separateStrings);
    set(java, "plugin", separateLabels);
    var third = new JavaConfiguration(options);
    return new Object[] {
      options, first, second, third, first, strings, separateStrings, labels, separateLabels
    };
  }

  private static void assertAliases(Object[] page) {
    var options = ((BuildOptions) page[0]).get(JavaOptions.class);
    var first = (JavaConfiguration) page[1];
    var second = (JavaConfiguration) page[2];
    var third = (JavaConfiguration) page[3];
    assertThat(first).isSameInstanceAs(page[4]);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first.getDefaultJvmFlags()).isSameInstanceAs(page[5]);
    assertThat(second.getDefaultJvmFlags()).isSameInstanceAs(page[5]);
    assertThat(third.getDefaultJvmFlags()).isSameInstanceAs(page[6]);
    assertThat(options.getJvmOpts()).isSameInstanceAs(page[6]);
    assertThat(page[5]).isEqualTo(page[6]);
    assertThat(page[5]).isNotSameInstanceAs(page[6]);
    assertThat(first.getPlugins()).isSameInstanceAs(page[7]);
    assertThat(second.getPlugins()).isSameInstanceAs(page[7]);
    assertThat(third.getPlugins()).isSameInstanceAs(page[8]);
    assertThat(options.getPluginList()).isSameInstanceAs(page[8]);
    assertThat(page[7]).isEqualTo(page[8]);
    assertThat(page[7]).isNotSameInstanceAs(page[8]);
  }

  @Test
  public void sharedAndEqualDistinctStringAndLabelListsKeepTheirOptionsAliases() throws Exception {
    Object[] source = aliasPage();
    assertAliases(source);
    byte[] bytes = encode(source);
    for (int attempt = 0; attempt < 3; attempt++) {
      assertAliases((Object[]) decode(bytes));
    }
    var reverse = (Object[]) decode(encode(new Object[] {source[3], source[0]}));
    assertThat(((JavaConfiguration) reverse[0]).getPlugins())
        .isSameInstanceAs(((BuildOptions) reverse[1]).get(JavaOptions.class).getPluginList());
  }

  @Test
  public void nativeCopiesOfMutableListsDoNotAliasLaterOptionState() throws Exception {
    BuildOptions options = options();
    var strings = new ArrayList<>(ImmutableList.of("-Xms64m"));
    var labels =
        new ArrayList<>(ImmutableList.of(Label.parseCanonicalUnchecked("//plugins:before")));
    set(options.get(JavaOptions.class), "jvmopt", strings);
    set(options.get(JavaOptions.class), "plugin", labels);
    var source = new JavaConfiguration(options);
    strings.set(0, "-Xms128m");
    labels.set(0, Label.parseCanonicalUnchecked("//plugins:after"));
    var page = (Object[]) decode(encode(new Object[] {options, source}));
    var value = (JavaConfiguration) page[1];
    assertBehavior(source, value);
    assertThat(value.getDefaultJvmFlags()).containsExactly("-Xms64m");
    assertThat(value.getPlugins())
        .containsExactly(Label.parseCanonicalUnchecked("//plugins:before"));
    assertThat(value.getPlugins())
        .isNotSameInstanceAs(((BuildOptions) page[0]).get(JavaOptions.class).getPluginList());
  }

  private static SerializationData replace(
      SerializationData d, NestedSet<String> javac, NamedLabel optimizer) {
    return new SerializationData(
        javac,
        d.javaLauncherLabel(),
        d.useIjars(),
        d.useHeaderCompilation(),
        d.generateJavaDeps(),
        d.enforceOneVersion(),
        d.enforceOneVersionOnJavaTests(),
        d.javaClasspath(),
        d.inmemoryJdepsFiles(),
        d.defaultJvmFlags(),
        d.strictJavaDeps(),
        d.fixDepsTool(),
        d.proguardBinary(),
        optimizer,
        d.runLocalJavaOptimizations(),
        d.localJavaOptimizationConfiguration(),
        d.splitBytecodeOptimizationPass(),
        d.bytecodeOptimizationPassActions(),
        d.enforceProguardFileExtension(),
        d.runAndroidLint(),
        d.explicitJavaTestDeps(),
        d.pluginList(),
        d.experimentalTurbineAnnotationProcessing(),
        d.experimentalTurbineCpuReservation(),
        d.experimentalTurbineOutputRootRelativePath(),
        d.experimentalEnableJspecify(),
        d.disallowJavaImportExports());
  }

  @Test
  public void namedLabelAndFiniteOptionalPreserveSharedAndEqualDistinctWrappers() throws Exception {
    var label = Label.parseCanonicalUnchecked("//tools:optimizer");
    var shared = Optional.of(label);
    var separate = Optional.of(label);
    var first = NamedLabel.create("Optimizer", shared);
    var second = NamedLabel.create("Optimizer", shared);
    var third = NamedLabel.create("Optimizer", separate);
    var base = new JavaConfiguration(options()).serializationData();
    var fragment =
        JavaConfiguration.fromSerialization(replace(base, base.commandLineJavacFlags(), first));
    var page =
        (Object[])
            decode(encode(new Object[] {fragment, first, second, third, shared, separate, first}));
    assertThat(((JavaConfiguration) page[0]).getBytecodeOptimizer()).isSameInstanceAs(page[1]);
    assertThat(page[1]).isSameInstanceAs(page[6]);
    assertThat(page[1]).isEqualTo(page[2]);
    assertThat(page[1]).isNotSameInstanceAs(page[2]);
    assertThat(((NamedLabel) page[1]).label()).isSameInstanceAs(page[4]);
    assertThat(((NamedLabel) page[2]).label()).isSameInstanceAs(page[4]);
    assertThat(((NamedLabel) page[3]).label()).isSameInstanceAs(page[5]);
    assertThat(page[4]).isEqualTo(page[5]);
    assertThat(page[4]).isNotSameInstanceAs(page[5]);
    assertThrows(SerializationException.class, () -> encode(Optional.of("not a Label")));
  }

  @Test
  public void sharedCompoundStringDagAndFiniteFragmentOwnerRetainMetadata() throws Exception {
    BuildOptions options = options();
    var owner = new FragmentKey(options, JavaConfiguration.class);
    NestedSet<String> child;
    NestedSet<String> left;
    NestedSet<String> right;
    try (var _ = NestedSetOwnerScope.enter(owner)) {
      child = NestedSetBuilder.create(Order.NAIVE_LINK_ORDER, "-Aone", "-Atwo");
      left = NestedSetBuilder.<String>naiveLinkOrder().add("-Aleft").addTransitive(child).build();
      right = NestedSetBuilder.<String>naiveLinkOrder().add("-Aright").addTransitive(child).build();
    }
    var base = new JavaConfiguration(options).serializationData();
    var a = JavaConfiguration.fromSerialization(replace(base, left, base.bytecodeOptimizer()));
    var b = JavaConfiguration.fromSerialization(replace(base, right, base.bytecodeOptimizer()));
    var page = (Object[]) decode(encode(new Object[] {owner, child, a, b}));
    assertBehavior(a, (JavaConfiguration) page[2]);
    assertBehavior(b, (JavaConfiguration) page[3]);
    assertThat(((NestedSet<?>) page[1]).getOwner()).isSameInstanceAs(page[0]);
    assertThat(((JavaConfiguration) page[2]).serializationData().commandLineJavacFlags().getOwner())
        .isSameInstanceAs(page[0]);
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private Forgotten forget() throws Exception {
    Object[] page = aliasPage();
    var refs = ImmutableList.<WeakReference<Object>>builder();
    for (Object value : page) {
      refs.add(new WeakReference<>(value));
    }
    return new Forgotten(encode(page), refs.build());
  }

  @Test
  public void freshReaderRestoresAfterOriginalFragmentsOptionsAndListsCollect() throws Exception {
    Forgotten original = forget();
    for (var reference : original.originals()) {
      GcFinalization.awaitClear(reference);
    }
    assertAliases((Object[]) decode(original.bytes()));
  }

  private static Object[] wireFields(SerializationData d) {
    return new Object[] {
      d.commandLineJavacFlags(),
      d.javaLauncherLabel(),
      d.defaultJvmFlags(),
      d.fixDepsTool(),
      d.proguardBinary(),
      d.bytecodeOptimizer(),
      d.localJavaOptimizationConfiguration(),
      d.pluginList()
    };
  }

  private byte[] wire(
      JavaConfiguration source,
      Object[] fields,
      int oneVersion,
      int classpath,
      int strict,
      int flags)
      throws Exception {
    var registry =
        registry()
            .add(
                new ObjectCodec<JavaConfiguration>() {
                  @Override
                  public Class<JavaConfiguration> getEncodedClass() {
                    return JavaConfiguration.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, JavaConfiguration value, CodedOutputStream out)
                      throws SerializationException, IOException {
                    for (Object field : fields) {
                      c.serialize(field, out);
                    }
                    out.writeUInt32NoTag(oneVersion);
                    out.writeUInt32NoTag(classpath);
                    out.writeUInt32NoTag(strict);
                    out.writeSInt32NoTag(1);
                    out.writeSInt32NoTag(1);
                    out.writeUInt32NoTag(flags);
                  }

                  @Override
                  public JavaConfiguration deserialize(
                      DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    return encode(registry, source);
  }

  @Test
  public void malformedScalarTypedFieldsAndNativeOptimizerRestrictionsFailClosed()
      throws Exception {
    var source = new JavaConfiguration(options());
    for (int[] scalar :
        new int[][] {
          {3, 0, 0, 0},
          {0, 4, 0, 0},
          {0, 0, 5, 0},
          {0, 0, 0, 1 << 14},
          {0, 1, 0, 0},
          {0, 0, 0, 1 << 5}
        }) {
      assertThrows(
          SerializationException.class,
          () ->
              decode(
                  wire(
                      source,
                      wireFields(source.serializationData()),
                      scalar[0],
                      scalar[1],
                      scalar[2],
                      scalar[3])));
    }
    for (int index = 0; index < 8; index++) {
      Object[] fields = wireFields(source.serializationData());
      fields[index] = index == 3 ? Label.parseCanonicalUnchecked("//wrong:type") : "wrong-type";
      assertThrows(SerializationException.class, () -> decode(wire(source, fields, 0, 0, 0, 0)));
    }
    assertThrows(
        InvalidConfigurationException.class,
        () -> new JavaConfiguration(options("--bytecode_optimizers=Other")));
    assertThrows(
        InvalidConfigurationException.class,
        () -> new JavaConfiguration(options("--experimental_local_java_optimizations")));
    assertThrows(
        SerializationException.class, () -> encode(new FragmentKey(options(), Fragment.class)));
  }

  @Test
  public void unknownOwnerClassAndWrongOptionalMemoTypeFailBeforePublication() throws Exception {
    var keyRegistry =
        registry()
            .add(
                new ObjectCodec<FragmentKey>() {
                  @Override
                  public Class<FragmentKey> getEncodedClass() {
                    return FragmentKey.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, FragmentKey value, CodedOutputStream out)
                      throws IOException {
                    out.writeUInt32NoTag(1);
                  }

                  @Override
                  public FragmentKey deserialize(DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    assertThrows(
        SerializationException.class,
        () -> decode(encode(keyRegistry, new FragmentKey(options(), JavaConfiguration.class))));
    var optionalRegistry =
        registry()
            .add(
                new ObjectCodec<Optional>() {
                  @Override
                  public Class<Optional> getEncodedClass() {
                    return Optional.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, Optional value, CodedOutputStream out)
                      throws IOException, SerializationException {
                    c.serialize("wrong-type", out);
                  }

                  @Override
                  public Optional deserialize(DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    assertThrows(
        SerializationException.class, () -> decode(encode(optionalRegistry, Optional.absent())));
  }

  @Test
  public void truncationTrailingBytesAndStructuralLimitsFailWithoutPublication() throws Exception {
    byte[] bytes = encode(aliasPage());
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(3, 30000, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(50000, 2, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(50000, 30000, 2, 65536, 100000, 16L << 20),
            new SerializationLimits(50000, 30000, 64, 1, 100000, 16L << 20),
            new SerializationLimits(50000, 30000, 64, 65536, 100000, 100))) {
      var operation = NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits);
      assertThrows(SerializationException.class, () -> operation.deserializeMemoized(bytes));
      assertThat(operation.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
    }
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(SerializationException.class, () -> unbounded.deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoized(new JavaConfiguration(options())));
  }
}
