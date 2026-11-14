// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CompilationMode;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.InvalidConfigurationException;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.cpp.CppConfiguration;
import com.google.devtools.build.lib.rules.cpp.CppConfiguration.SerializationData;
import com.google.devtools.build.lib.rules.cpp.CppOptions;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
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

/**
 * Native derived flags, profiles and seven cached list occurrences, independent of current options.
 */
@RunWith(JUnit4.class)
public final class NativeCppConfigurationCodecTest {
  private static final ImmutableList<Class<? extends FragmentOptions>> CLASSES =
      ImmutableList.of(CoreOptions.class, CppOptions.class);
  private static final ImmutableList<String> LIST_OPTIONS =
      ImmutableList.of(
          "conlyopt", "copt", "cxxopt", "objccopt", "linkopt", "ltoindexopt", "ltobackendopt");
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 100000, 16L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(CLASSES, "f".repeat(64), true));
    NativeCppConfigurationCodec.registerWith(registry);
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

  private static void set(CppOptions options, String name, Object value) {
    OptionDefinition.getOptionDefinitions(CppOptions.class).stream()
        .filter(field -> field.getOptionName().equals(name))
        .findFirst()
        .orElseThrow()
        .setValue(options, value);
  }

  private static ImmutableList<ImmutableList<String>> lists(SerializationData data) {
    return ImmutableList.of(
        data.conlyopts(),
        data.copts(),
        data.cxxopts(),
        data.objcopts(),
        data.linkopts(),
        data.ltoindexOptions(),
        data.ltobackendOptions());
  }

  private static void assertBehavior(CppConfiguration expected, CppConfiguration actual) {
    assertThat(actual).isNotSameInstanceAs(expected);
    assertThat(actual.serializationData()).isEqualTo(expected.serializationData());
    assertThat(actual.getCompilationMode()).isSameInstanceAs(expected.getCompilationMode());
    assertThat(actual.shouldStripBinaries()).isEqualTo(expected.shouldStripBinaries());
    assertThat(actual.collectCodeCoverage()).isEqualTo(expected.collectCodeCoverage());
    assertThat(actual.appleGenerateDsym()).isEqualTo(expected.appleGenerateDsym());
    assertThat(actual.getCopts()).isEqualTo(expected.getCopts());
    assertThat(actual.getLinkopts()).isEqualTo(expected.getLinkopts());
    assertThat(actual.getFdoOptimizeLabel()).isEqualTo(expected.getFdoOptimizeLabel());
    assertThat(actual.getFdoZipper()).isEqualTo(expected.getFdoZipper());
  }

  @Test
  public void nativeModeStripCoverageAndDsymCombinationsPreserveDerivedBehavior() throws Exception {
    for (CompilationMode mode : CompilationMode.values()) {
      for (String strip : List.of("always", "sometimes", "never")) {
        for (int bits = 0; bits < 4; bits++) {
          var source =
              new CppConfiguration(
                  options(
                      "--compilation_mode=" + mode,
                      "--strip=" + strip,
                      "--collect_code_coverage=" + ((bits & 1) != 0),
                      "--apple_generate_dsym=" + ((bits & 2) != 0)));
          assertBehavior(source, (CppConfiguration) decode(encode(source)));
        }
      }
    }
  }

  @Test
  public void nativeLabelAndAllFourAbsoluteProfileFieldsKeepTheirObservedValues() throws Exception {
    var label = new CppConfiguration(options("--fdo_optimize=//profiles:optimized"));
    assertBehavior(label, (CppConfiguration) decode(encode(label)));
    assertThat(label.serializationData().fdoPath()).isNull();
    assertThat(label.getFdoOptimizeLabel())
        .isEqualTo(Label.parseCanonicalUnchecked("//profiles:optimized"));
    var absolute =
        new CppConfiguration(
            options(
                "--enable_remaining_fdo_absolute_paths",
                "--enable_propeller_optimize_absolute_paths",
                "--fdo_optimize=/profiles/fdo.afdo",
                "--cs_fdo_absolute_path=/profiles/cs.afdo",
                "--propeller_optimize_absolute_cc_profile=/profiles/cc.prof",
                "--propeller_optimize_absolute_ld_profile=/profiles/ld.prof"));
    var restored = (CppConfiguration) decode(encode(absolute));
    assertBehavior(absolute, restored);
    var data = restored.serializationData();
    assertThat(data.fdoPath()).isEqualTo("/profiles/fdo.afdo");
    assertThat(data.csFdoAbsolutePath()).isEqualTo("/profiles/cs.afdo");
    assertThat(data.propellerOptimizeAbsoluteCCProfile()).isEqualTo("/profiles/cc.prof");
    assertThat(data.propellerOptimizeAbsoluteLdProfile()).isEqualTo("/profiles/ld.prof");
    assertThat(data.fdoOptimizeLabel()).isNull();
  }

  private static Object[] aliasPage() throws Exception {
    BuildOptions options = options();
    CppOptions cpp = options.get(CppOptions.class);
    var shared = ImmutableList.of("--first", "--second");
    var distinct = ImmutableList.copyOf(new ArrayList<>(shared));
    for (String name : LIST_OPTIONS) {
      set(cpp, name, shared);
    }
    var first = new CppConfiguration(options);
    var second = new CppConfiguration(options);
    for (String name : LIST_OPTIONS) {
      set(cpp, name, distinct);
    }
    set(cpp, "experimental_omitfp", true);
    var third = new CppConfiguration(options);
    return new Object[] {options, first, second, third, shared, distinct, first};
  }

  private static void assertAliases(Object[] page) {
    var options = (BuildOptions) page[0];
    var first = (CppConfiguration) page[1];
    var second = (CppConfiguration) page[2];
    var third = (CppConfiguration) page[3];
    assertThat(first).isSameInstanceAs(page[6]);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(page[4]).isEqualTo(page[5]);
    assertThat(page[4]).isNotSameInstanceAs(page[5]);
    for (CppConfiguration fragment : ImmutableList.of(first, second, third)) {
      assertThat(fragment.serializationData().cppOptions())
          .isSameInstanceAs(options.get(CppOptions.class));
    }
    for (int index = 0; index < 7; index++) {
      if (index
          != 4) { // Native linkopts always uses its own builder, even before omitfp is enabled.
        assertThat(lists(first.serializationData()).get(index)).isSameInstanceAs(page[4]);
        assertThat(lists(second.serializationData()).get(index)).isSameInstanceAs(page[4]);
        assertThat(lists(third.serializationData()).get(index)).isSameInstanceAs(page[5]);
      }
    }
    for (String name : LIST_OPTIONS) {
      Object option =
          OptionDefinition.getOptionDefinitions(CppOptions.class).stream()
              .filter(field -> field.getOptionName().equals(name))
              .findFirst()
              .orElseThrow()
              .getValue(options.get(CppOptions.class));
      assertThat(option).isSameInstanceAs(page[5]);
    }
    assertThat(first.getLinkopts()).containsExactly("--first", "--second").inOrder();
    assertThat(first.getLinkopts()).isNotSameInstanceAs(second.getLinkopts());
    assertThat(first.getLinkopts()).isNotSameInstanceAs(page[4]);
    assertThat(third.getLinkopts())
        .containsExactly("--first", "--second", "-Wl,--eh-frame-hdr")
        .inOrder();
    assertThat(first.isOmitfp())
        .isTrue(); // Getter reads current options, unlike cached native linkopts.
    assertThat(first.getCopts())
        .containsExactly(
            "-fomit-frame-pointer",
            "-fasynchronous-unwind-tables",
            "-DNO_FRAME_POINTER",
            "--first",
            "--second")
        .inOrder();
  }

  @Test
  public void sevenNativeCachedListsAndOptionsKeepSharedDistinctAndDerivedOccurrences()
      throws Exception {
    Object[] source = aliasPage();
    assertAliases(source);
    byte[] bytes = encode(source);
    for (int repeat = 0; repeat < 3; repeat++) {
      assertAliases((Object[]) decode(bytes));
    }
    Object[] reverse = (Object[]) decode(encode(new Object[] {source[3], source[0]}));
    var fragment = (CppConfiguration) reverse[0];
    var options = (BuildOptions) reverse[1];
    assertThat(fragment.serializationData().cppOptions())
        .isSameInstanceAs(options.get(CppOptions.class));
    assertThat(fragment.serializationData().copts())
        .isSameInstanceAs(options.get(CppOptions.class).getCoptList());
  }

  @Test
  public void mutableOptionListsAndLaterScalarChangesDoNotReplaceNativeSnapshots()
      throws Exception {
    BuildOptions options =
        options(
            "--compilation_mode=opt",
            "--strip=always",
            "--collect_code_coverage",
            "--apple_generate_dsym");
    var mutable = new ArrayList<>(List.of("--before"));
    for (String name : LIST_OPTIONS) {
      set(options.get(CppOptions.class), name, mutable);
    }
    var source = new CppConfiguration(options);
    mutable.set(0, "--after");
    set(options.get(CppOptions.class), "apple_generate_dsym", false);
    set(options.get(CppOptions.class), "strip", CppConfiguration.StripMode.NEVER);
    OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
        .filter(field -> field.getOptionName().equals("compilation_mode"))
        .findFirst()
        .orElseThrow()
        .setValue(options.get(CoreOptions.class), CompilationMode.DBG);
    OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
        .filter(field -> field.getOptionName().equals("collect_code_coverage"))
        .findFirst()
        .orElseThrow()
        .setValue(options.get(CoreOptions.class), false);
    Object[] restored = (Object[]) decode(encode(new Object[] {options, source}));
    var fragment = (CppConfiguration) restored[1];
    var build = (BuildOptions) restored[0];
    assertBehavior(source, fragment);
    for (var list : lists(fragment.serializationData())) {
      assertThat(list).containsExactly("--before");
    }
    assertThat(build.get(CppOptions.class).getCoptList()).containsExactly("--after");
    assertThat(fragment.getCompilationMode()).isSameInstanceAs(CompilationMode.OPT);
    assertThat(build.get(CoreOptions.class).getCompilationMode())
        .isSameInstanceAs(CompilationMode.DBG);
    assertThat(fragment.shouldStripBinaries()).isTrue();
    assertThat(fragment.collectCodeCoverage()).isTrue();
    assertThat(fragment.appleGenerateDsym()).isTrue();
    assertThat(fragment.serializationData().copts())
        .isNotSameInstanceAs(build.get(CppOptions.class).getCoptList());
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private Forgotten forget() throws Exception {
    Object[] page = aliasPage();
    var refs = ImmutableList.<WeakReference<Object>>builder();
    for (Object value : page) {
      refs.add(new WeakReference<>(value));
    }
    refs.add(new WeakReference<>(((BuildOptions) page[0]).get(CppOptions.class)));
    return new Forgotten(encode(page), refs.build());
  }

  @Test
  public void freshReaderRestoresAfterAllOriginalFragmentsOptionsAndListsCollect()
      throws Exception {
    Forgotten source = forget();
    for (var ref : source.originals()) {
      GcFinalization.awaitClear(ref);
    }
    assertAliases((Object[]) decode(source.bytes()));
  }

  private static Object[] fields(SerializationData data) {
    return new Object[] {
      data.cppOptions(),
      data.conlyopts(),
      data.copts(),
      data.cxxopts(),
      data.objcopts(),
      data.linkopts(),
      data.ltoindexOptions(),
      data.ltobackendOptions(),
      data.fdoPath(),
      data.fdoOptimizeLabel(),
      data.csFdoAbsolutePath(),
      data.propellerOptimizeAbsoluteCCProfile(),
      data.propellerOptimizeAbsoluteLdProfile()
    };
  }

  private byte[] wire(CppConfiguration source, Object[] fields, int mode, int flags)
      throws Exception {
    var registry =
        registry()
            .add(
                new ObjectCodec<CppConfiguration>() {
                  @Override
                  public Class<CppConfiguration> getEncodedClass() {
                    return CppConfiguration.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, CppConfiguration value, CodedOutputStream out)
                      throws SerializationException, IOException {
                    for (Object field : fields) {
                      c.serialize(field, out);
                    }
                    out.writeUInt32NoTag(mode);
                    out.writeUInt32NoTag(flags);
                  }

                  @Override
                  public CppConfiguration deserialize(
                      DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    return encode(registry, source);
  }

  @Test
  public void malformedModeFlagsAndTypedFieldsRejectBeforePublication() throws Exception {
    var source = new CppConfiguration(options());
    for (int mode : new int[] {-1, 3}) {
      assertThrows(
          SerializationException.class,
          () -> decode(wire(source, fields(source.serializationData()), mode, 0)));
    }
    for (int flags : new int[] {-1, 8}) {
      assertThrows(
          SerializationException.class,
          () -> decode(wire(source, fields(source.serializationData()), 0, flags)));
    }
    for (int index = 0; index < 13; index++) {
      Object[] fields = fields(source.serializationData());
      fields[index] =
          index == 8 || index >= 10 ? Label.parseCanonicalUnchecked("//wrong:type") : "wrong-type";
      assertThrows(SerializationException.class, () -> decode(wire(source, fields, 0, 0)));
    }
    Object[] fields = fields(source.serializationData());
    fields[1] = ImmutableList.of(Label.parseCanonicalUnchecked("//wrong:list_element"));
    assertThrows(SerializationException.class, () -> decode(wire(source, fields, 0, 0)));
  }

  @Test
  public void malformedProfilePathsAndMutuallyExclusiveFdoStateFailClosed() throws Exception {
    var source = new CppConfiguration(options());
    for (int index : new int[] {8, 10, 11, 12}) {
      for (String text : List.of("relative.prof", "/tmp/../profile.prof", "/")) {
        Object[] fields = fields(source.serializationData());
        fields[index] = text;
        assertThrows(SerializationException.class, () -> decode(wire(source, fields, 0, 0)));
      }
    }
    Object[] fields = fields(source.serializationData());
    fields[8] = "/profiles/fdo.afdo";
    fields[9] = Label.parseCanonicalUnchecked("//profiles:fdo");
    assertThrows(SerializationException.class, () -> decode(wire(source, fields, 0, 0)));
    assertThrows(
        InvalidConfigurationException.class,
        () ->
            new CppConfiguration(
                options("--enable_remaining_fdo_absolute_paths", "--fdo_optimize=relative.prof")));
    assertThrows(
        InvalidConfigurationException.class,
        () ->
            new CppConfiguration(
                options(
                    "--noenable_remaining_fdo_absolute_paths",
                    "--fdo_optimize=/profiles/disabled.afdo")));
  }

  @Test
  public void truncationTrailingBytesStructuralBudgetsAndUnboundedContextsReject()
      throws Exception {
    byte[] bytes = encode(aliasPage());
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(2, 10000, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 2, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 2, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 1, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 65536, 100000, 100))) {
      var op = NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits);
      assertThrows(SerializationException.class, () -> op.deserializeMemoized(bytes));
      assertThat(op.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
      assertThat(op.snapshot().objects()).isAtMost(limits.maxObjects());
    }
    var unbounded = new ObjectCodecs(registry().build());
    byte[] root = encode(new CppConfiguration(options()));
    assertThrows(SerializationException.class, () -> unbounded.deserializeMemoized(root));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoized(new CppConfiguration(options())));
  }
}
