// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.ShellConfiguration;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.test.CoverageConfiguration;
import com.google.devtools.build.lib.analysis.test.CoverageConfiguration.CoverageOptions;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.common.options.OptionDefinition;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native materialized fields, one-memo aliases, and refusal without ambient reconstruction. */
@RunWith(JUnit4.class)
public final class NativeShellAndCoverageFragmentCodecsTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 256, 64, 4096, 100000, 16L << 20);
  private static final ImmutableList<Class<? extends FragmentOptions>> OPTION_CLASSES =
      ImmutableList.of(CoreOptions.class, ShellConfiguration.Options.class, CoverageOptions.class);

  @Before
  public void installExplicitShellFinder() {
    ShellConfiguration.injectShellExecutableFinder(
        ShellConfiguration.Options::getShellExecutable, ImmutableMap.of());
  }

  @After
  public void restoreNativeShellFinder() {
    assertThat(BazelRuleClassProvider.create()).isNotNull();
  }

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    new NativeBuildOptionsCodec(OPTION_CLASSES, "a".repeat(64)).registerWith(registry);
    NativeShellAndCoverageFragmentCodecs.registerWith(registry);
    registry.add(new ArrayCodec());
    return registry;
  }

  private static byte[] encode(Object value) throws SerializationException {
    return encode(new ObjectCodecs(registry().build()), value);
  }

  private static byte[] encode(ObjectCodecs codecs, Object value) throws SerializationException {
    var out = new ByteArrayOutputStream();
    codecs.serializeMemoizedToStream(value, out, 256, LIMITS.newAdmission());
    return out.toByteArray();
  }

  private static Object decode(byte[] bytes) throws SerializationException {
    return new ObjectCodecs(registry().build()).deserializeMemoized(bytes, LIMITS.newAdmission());
  }

  private static BuildOptions options(boolean coverage) throws Exception {
    return BuildOptions.of(
        OPTION_CLASSES,
        "--shell_executable=/bin/native-shell",
        "--collect_code_coverage=" + coverage,
        "--coverage_output_generator=//coverage:output",
        "--coverage_report_generator=//coverage:report");
  }

  private static Object[] nativePage() throws Exception {
    BuildOptions first = options(true);
    var builder = BuildOptions.builder();
    for (FragmentOptions leaf : first.getNativeOptions()) {
      builder.addNormalizedFragmentOptionsForSerialization(leaf);
    }
    BuildOptions second = builder.build();
    BuildOptions third = first.clone();
    PathFragment path = first.get(ShellConfiguration.Options.class).getShellExecutable();
    third
        .get(ShellConfiguration.Options.class)
        .setShellExecutable(PathFragment.create(path.getPathString()));
    var shell = new ShellConfiguration(first);
    var coverage = new CoverageConfiguration(first);
    return new Object[] {
      first,
      second,
      third,
      shell,
      new ShellConfiguration(second),
      new ShellConfiguration(third),
      coverage,
      new CoverageConfiguration(second),
      new CoverageConfiguration(third),
      path,
      first.get(CoverageOptions.class),
      shell,
      coverage
    };
  }

  private static void assertPage(Object[] page) {
    var first = (BuildOptions) page[0];
    var second = (BuildOptions) page[1];
    var third = (BuildOptions) page[2];
    assertThat(second).isNotSameInstanceAs(first);
    assertThat(third).isNotSameInstanceAs(first);
    assertThat(second.checksum()).isEqualTo(first.checksum());
    assertThat(third.checksum()).isEqualTo(first.checksum());
    for (var type : OPTION_CLASSES) {
      assertThat(second.get(type)).isSameInstanceAs(first.get(type));
      assertThat(third.get(type)).isNotSameInstanceAs(first.get(type));
      assertThat(third.get(type)).isEqualTo(first.get(type));
    }
    var shell = (ShellConfiguration) page[3];
    PathFragment path = first.get(ShellConfiguration.Options.class).getShellExecutable();
    assertThat(shell.defaultShellExecutableForSerialization()).isSameInstanceAs(path);
    assertThat(((ShellConfiguration) page[4]).defaultShellExecutableForSerialization())
        .isSameInstanceAs(path);
    assertThat(((ShellConfiguration) page[5]).defaultShellExecutableForSerialization())
        .isSameInstanceAs(third.get(ShellConfiguration.Options.class).getShellExecutable());
    assertThat(((ShellConfiguration) page[5]).defaultShellExecutableForSerialization())
        .isNotSameInstanceAs(path);
    assertThat(page[9]).isSameInstanceAs(path);
    assertThat(path.getPathString()).isEqualTo("/bin/native-shell");
    var coverage = (CoverageConfiguration) page[6];
    assertThat(coverage.optionsForSerialization())
        .isSameInstanceAs(first.get(CoverageOptions.class));
    assertThat(((CoverageConfiguration) page[7]).optionsForSerialization())
        .isSameInstanceAs(first.get(CoverageOptions.class));
    assertThat(((CoverageConfiguration) page[8]).optionsForSerialization())
        .isSameInstanceAs(third.get(CoverageOptions.class));
    assertThat(page[10]).isSameInstanceAs(first.get(CoverageOptions.class));
    assertThat(coverage.isCodeCoverageEnabled()).isTrue();
    assertThat(coverage.outputGenerator())
        .isEqualTo(Label.parseCanonicalUnchecked("//coverage:output"));
    assertThat(coverage.reportGenerator())
        .isEqualTo(Label.parseCanonicalUnchecked("//coverage:report"));
    assertThat(page[11]).isSameInstanceAs(shell);
    assertThat(page[12]).isSameInstanceAs(coverage);
  }

  @Test
  public void nativeConstructorsAndSharedDistinctOptionsAndPathsSurviveOneMemo() throws Exception {
    Object[] original = nativePage();
    assertPage(original);
    byte[] bytes = encode(original);
    for (int i = 0; i < 3; i++) {
      Object[] restored = (Object[]) decode(bytes);
      assertPage(restored);
      assertThat(restored[3]).isNotSameInstanceAs(original[3]);
      assertThat(restored[6]).isNotSameInstanceAs(original[6]);
    }
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private static Forgotten encodeAndForget() throws Exception {
    Object[] page = nativePage();
    var references = ImmutableList.<WeakReference<Object>>builder();
    for (Object value : page) {
      references.add(new WeakReference<>(value));
    }
    for (FragmentOptions leaf : ((BuildOptions) page[0]).getNativeOptions()) {
      references.add(new WeakReference<>(leaf));
    }
    return new Forgotten(encode(page), references.build());
  }

  @Test
  public void freshReadersNeedNoLiveOriginalOptionsOrFragmentBaseline() throws Exception {
    Forgotten forgotten = encodeAndForget();
    for (var original : forgotten.originals()) {
      GcFinalization.awaitClear(original);
    }
    ShellConfiguration.injectShellExecutableFinder(
        ignored -> {
          throw new AssertionError("decode must not consult a finder");
        },
        ImmutableMap.of());
    for (int i = 0; i < 3; i++) {
      assertPage((Object[]) decode(forgotten.bytes()));
    }
  }

  @Test
  public void nullShellAndDisabledCoverageRemainDistinctFromEnabledNullLabels() throws Exception {
    ShellConfiguration.injectShellExecutableFinder(ignored -> null, ImmutableMap.of());
    BuildOptions enabled = options(true);
    CoverageOptions leaf = enabled.get(CoverageOptions.class);
    for (var field : OptionDefinition.getOptionDefinitions(CoverageOptions.class)) {
      field.setValue(leaf, null);
    }
    byte[] bytes =
        encode(
            new Object[] {
              new ShellConfiguration(enabled),
              new CoverageConfiguration(options(false)),
              new CoverageConfiguration(enabled),
              leaf
            });
    ShellConfiguration.injectShellExecutableFinder(
        ignored -> {
          throw new AssertionError("decode must not consult a finder");
        },
        ImmutableMap.of());
    Object[] restored = (Object[]) decode(bytes);
    assertThat(((ShellConfiguration) restored[0]).defaultShellExecutableForSerialization())
        .isNull();
    var disabled = (CoverageConfiguration) restored[1];
    assertThat(disabled.isCodeCoverageEnabled()).isFalse();
    assertThat(disabled.optionsForSerialization()).isNull();
    assertThat(disabled.outputGenerator()).isNull();
    assertThat(disabled.reportGenerator()).isNull();
    var active = (CoverageConfiguration) restored[2];
    assertThat(active.isCodeCoverageEnabled()).isTrue();
    assertThat(active.optionsForSerialization()).isSameInstanceAs(restored[3]);
    assertThat(active.outputGenerator()).isNull();
    assertThat(active.reportGenerator()).isNull();
  }

  @Test
  public void unknownFragmentSubclassesCannotUseMaterializedBaseFields() throws Exception {
    BuildOptions options = options(true);
    assertThrows(SerializationException.class, () -> encode(new ShellConfiguration(options) {}));
    assertThrows(SerializationException.class, () -> encode(new CoverageConfiguration(options) {}));
  }

  @Test
  public void forgedWrongTypedMemoReferencesAreRejected() throws Exception {
    BuildOptions options = options(true);
    var shellRegistry =
        registry()
            .add(
                new WrongFieldCodec<>(
                    ShellConfiguration.class, options.get(CoverageOptions.class)));
    byte[] badShell =
        encode(new ObjectCodecs(shellRegistry.build()), new ShellConfiguration(options));
    assertThat(assertThrows(SerializationException.class, () -> decode(badShell)))
        .hasMessageThat()
        .contains("nullable native shell path");
    var coverageRegistry =
        registry()
            .add(
                new WrongFieldCodec<>(CoverageConfiguration.class, options.get(CoreOptions.class)));
    byte[] badCoverage =
        encode(new ObjectCodecs(coverageRegistry.build()), new CoverageConfiguration(options));
    assertThat(assertThrows(SerializationException.class, () -> decode(badCoverage)))
        .hasMessageThat()
        .contains("nullable native coverage options");
  }

  @Test
  public void noncanonicalPathTruncationAndTrailingBytesFailClosed() throws Exception {
    var forged =
        registry()
            .add(
                new ObjectCodec<PathFragment>() {
                  @Override
                  public Class<PathFragment> getEncodedClass() {
                    return PathFragment.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext context, PathFragment path, CodedOutputStream out)
                      throws IOException {
                    out.writeStringNoTag("a/.");
                  }

                  @Override
                  public PathFragment deserialize(
                      DeserializationContext context, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    byte[] badPath =
        encode(new ObjectCodecs(forged.build()), new ShellConfiguration(options(true)));
    assertThrows(SerializationException.class, () -> decode(badPath));
    byte[] bytes = encode(nativePage());
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
  }

  @Test
  public void declaredAllocationAndMemoAdmissionPrecedeRestorationAndRequireBoundedContext()
      throws Exception {
    byte[] bytes = encode(nativePage());
    var codecs = new ObjectCodecs(registry().build());
    for (SerializationLimits limit :
        ImmutableList.of(
            new SerializationLimits(10000, 2, 64, 4096, 100000, 1L << 20),
            new SerializationLimits(10000, 256, 64, 4096, 100000, 16),
            new SerializationLimits(10000, 256, 64, 1, 100000, 1L << 20))) {
      var admission = limit.newAdmission();
      assertThrows(
          SerializationException.class, () -> codecs.deserializeMemoized(bytes, admission));
      assertThat(admission.snapshot().allocationBytes()).isAtMost(limit.maxAllocationBytes());
      assertThat(admission.snapshot().memoReservations()).isAtMost(limit.maxMemoEntries());
    }
    byte[] shellRoot = encode(new ShellConfiguration(options(true)));
    assertThrows(SerializationException.class, () -> codecs.deserializeMemoized(shellRoot));
    assertThrows(
        SerializationException.class,
        () ->
            codecs.serializeMemoizedToStream(
                new ShellConfiguration(options(true)), new ByteArrayOutputStream(), 256));
  }

  private record WrongFieldCodec<T>(Class<T> type, Object field) implements ObjectCodec<T> {
    @Override
    public Class<T> getEncodedClass() {
      return type;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, T value, CodedOutputStream out)
        throws SerializationException, IOException {
      context.serialize(field, out);
    }

    @Override
    public T deserialize(DeserializationContext context, CodedInputStream in) {
      throw new AssertionError("writer only");
    }
  }

  private static final class ArrayCodec implements ObjectCodec<Object[]> {
    @Override
    public Class<Object[]> getEncodedClass() {
      return Object[].class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, Object[] values, CodedOutputStream out)
        throws SerializationException, IOException {
      if (values.length > 32) {
        throw new SerializationException("Oversized test envelope");
      }
      context.getDependency(Admission.class).reserveCollection(values.length, 8, 16);
      out.writeUInt32NoTag(values.length);
      for (Object value : values) {
        context.serialize(value, out);
      }
    }

    @Override
    public Object[] deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      int length = in.readUInt32();
      if (length < 0 || length > 32 || length > in.getBytesUntilLimit()) {
        throw new SerializationException("Oversized or truncated test envelope");
      }
      context.getDependency(Admission.class).reserveCollection(length, 8, 16);
      Object[] result = new Object[length];
      for (int i = 0; i < length; i++) {
        result[i] = context.deserialize(in);
      }
      return result;
    }
  }
}
