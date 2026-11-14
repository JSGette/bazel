// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.rules.apple.AppleCommandLineOptions;
import com.google.devtools.build.lib.rules.apple.DottedVersion;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.devtools.common.options.OptionDefinition;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact native spelling and shared Option/version identity without global version interning. */
@RunWith(JUnit4.class)
public final class NativeDottedVersionCodecTest {
  private static final ImmutableList<Class<? extends FragmentOptions>> CLASSES =
      ImmutableList.of(AppleCommandLineOptions.class);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 1000, 64, 4096, 100000, 16L << 20);

  private static ObjectCodecRegistry.Builder registry() {
    return registry(4096);
  }

  private static ObjectCodecRegistry.Builder registry(int maximumElements) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    new NativeBuildOptionsCodec(CLASSES, "e".repeat(64), 65536, maximumElements)
        .registerWith(registry);
    registry.add(new BundleCodec());
    return registry;
  }

  private static byte[] encode(Object value) throws SerializationException {
    return encode(registry(), value);
  }

  private static byte[] encode(ObjectCodecRegistry.Builder registry, Object value)
      throws SerializationException {
    var out = new ByteArrayOutputStream();
    new ObjectCodecs(registry.build())
        .serializeMemoizedToStream(value, out, 256, LIMITS.newAdmission());
    return out.toByteArray();
  }

  private static Object decode(byte[] bytes) throws SerializationException {
    return new ObjectCodecs(registry().build()).deserializeMemoized(bytes, LIMITS.newAdmission());
  }

  @Test
  public void exactNativeSpellingComponentsAndComparisonSurviveFreshReaders() throws Exception {
    for (String text :
        List.of(
            "0",
            "01.002.0",
            "17.0.0",
            "17",
            "1.2beta3",
            "1.02RC3",
            "1.0.0.experimental.ignored!suffix")) {
      DottedVersion source = DottedVersion.fromString(text);
      for (int repeat = 0; repeat < 3; repeat++) {
        var restored = (DottedVersion) decode(encode(source));
        assertThat(restored).isEqualTo(source);
        assertThat(restored).isNotSameInstanceAs(source);
        assertThat(restored.toString()).isEqualTo(text);
        assertThat(restored.numComponents()).isEqualTo(source.numComponents());
        assertThat(restored.hasAlphabeticCharacters()).isEqualTo(source.hasAlphabeticCharacters());
        assertThat(restored.hashCode()).isEqualTo(source.hashCode());
        for (int components = 1; components <= 5; components++) {
          assertThat(restored.toStringWithComponents(components))
              .isEqualTo(source.toStringWithComponents(components));
          assertThat(restored.toStringWithMinimumComponents(components))
              .isEqualTo(source.toStringWithMinimumComponents(components));
        }
        for (String other : List.of("0", "1.2beta4", "17.0.1", "18")) {
          DottedVersion compared = DottedVersion.fromString(other);
          assertThat(restored.compareTo(compared)).isEqualTo(source.compareTo(compared));
        }
      }
    }
  }

  private record Bundle(
      BuildOptions first,
      BuildOptions second,
      DottedVersion.Option shared,
      DottedVersion.Option separateWrapper,
      DottedVersion.Option separateVersionWrapper,
      DottedVersion version,
      DottedVersion separateVersion,
      DottedVersion shortSpelling) {}

  private static void set(AppleCommandLineOptions options, String name, Object value) {
    OptionDefinition.getOptionDefinitions(AppleCommandLineOptions.class).stream()
        .filter(field -> field.getOptionName().equals(name))
        .findFirst()
        .orElseThrow()
        .setValue(options, value);
  }

  private static Bundle sourceBundle() throws Exception {
    BuildOptions first = BuildOptions.of(CLASSES);
    DottedVersion version = DottedVersion.fromString("17.0.0");
    DottedVersion separateVersion = DottedVersion.fromString("17.0.0");
    DottedVersion shortSpelling = DottedVersion.fromString("17");
    DottedVersion.Option shared = DottedVersion.option(version);
    DottedVersion.Option separateWrapper = DottedVersion.option(version);
    DottedVersion.Option separateVersionWrapper = DottedVersion.option(separateVersion);
    var options = first.get(AppleCommandLineOptions.class);
    set(options, "ios_minimum_os", shared);
    set(options, "macos_minimum_os", separateWrapper);
    set(options, "tvos_minimum_os", separateVersionWrapper);
    set(options, "watchos_minimum_os", DottedVersion.option(shortSpelling));
    return new Bundle(
        first,
        first.clone(),
        shared,
        separateWrapper,
        separateVersionWrapper,
        version,
        separateVersion,
        shortSpelling);
  }

  private static void assertAliases(Bundle value) {
    assertThat(value.first()).isNotSameInstanceAs(value.second());
    var first = value.first().get(AppleCommandLineOptions.class);
    var second = value.second().get(AppleCommandLineOptions.class);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first.getIosMinimumOs()).isSameInstanceAs(value.shared());
    assertThat(second.getIosMinimumOs()).isSameInstanceAs(value.shared());
    assertThat(first.getMacosMinimumOs()).isSameInstanceAs(value.separateWrapper());
    assertThat(second.getMacosMinimumOs()).isSameInstanceAs(value.separateWrapper());
    assertThat(first.getTvosMinimumOs()).isSameInstanceAs(value.separateVersionWrapper());
    assertThat(value.shared()).isEqualTo(value.separateWrapper());
    assertThat(value.shared()).isNotSameInstanceAs(value.separateWrapper());
    assertThat(value.shared().get()).isSameInstanceAs(value.version());
    assertThat(value.separateWrapper().get()).isSameInstanceAs(value.version());
    assertThat(value.separateVersionWrapper().get()).isSameInstanceAs(value.separateVersion());
    assertThat(value.separateVersion()).isEqualTo(value.version());
    assertThat(value.separateVersion()).isNotSameInstanceAs(value.version());
    assertThat(first.getWatchosMinimumOs().get()).isSameInstanceAs(value.shortSpelling());
    assertThat(value.shortSpelling()).isEqualTo(value.version());
    assertThat(first.getWatchosMinimumOs()).isNotEqualTo(value.shared());
    assertThat(first.getWatchosMinimumOs().toString()).isEqualTo("17");
    assertThat(value.shared().toString()).isEqualTo("17.0.0");
    assertThat(value.second().checksum()).isEqualTo(value.first().checksum());
  }

  @Test
  public void nativeOptionsWrappersAndActualVersionsShareOnlyObservedOccurrences()
      throws Exception {
    Bundle source = sourceBundle();
    assertAliases(source);
    byte[] bytes = encode(source);
    for (int repeat = 0; repeat < 3; repeat++) {
      assertAliases((Bundle) decode(bytes));
    }
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Object>> originals) {}

  private static Forgotten forget() throws Exception {
    Bundle source = sourceBundle();
    var refs = ImmutableList.<WeakReference<Object>>builder();
    for (Object value :
        List.of(
            source.first(),
            source.second(),
            source.shared(),
            source.separateWrapper(),
            source.separateVersionWrapper(),
            source.version(),
            source.separateVersion(),
            source.shortSpelling())) {
      refs.add(new WeakReference<>(value));
    }
    return new Forgotten(encode(source), refs.build());
  }

  @Test
  public void freshReadersNeedNoOriginalVersionOrOptionsBaseline() throws Exception {
    Forgotten source = forget();
    for (var ref : source.originals()) {
      GcFinalization.awaitClear(ref);
    }
    for (int repeat = 0; repeat < 3; repeat++) {
      assertAliases((Bundle) decode(source.bytes()));
    }
  }

  private static byte[] versionWire(String text) throws Exception {
    var malformed =
        registry()
            .add(
                new ObjectCodec<DottedVersion>() {
                  @Override
                  public Class<DottedVersion> getEncodedClass() {
                    return DottedVersion.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, DottedVersion value, CodedOutputStream out)
                      throws IOException {
                    out.writeStringNoTag(text);
                  }

                  @Override
                  public DottedVersion deserialize(DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    return encode(malformed, DottedVersion.fromString("1"));
  }

  @Test
  public void malformedVersionsAndWrongOptionMemoTypeFailClosed() throws Exception {
    for (String text : List.of("", "abc", "1..2", "-1", "1.2147483648", "1.2!")) {
      byte[] bytes = versionWire(text);
      assertThrows(SerializationException.class, () -> decode(bytes));
    }
    var malformed =
        registry()
            .add(
                new ObjectCodec<DottedVersion.Option>() {
                  @Override
                  public Class<DottedVersion.Option> getEncodedClass() {
                    return DottedVersion.Option.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, DottedVersion.Option value, CodedOutputStream out)
                      throws SerializationException, IOException {
                    c.serialize(BuildOptions.builder().build(), out);
                  }

                  @Override
                  public DottedVersion.Option deserialize(
                      DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    byte[] bytes = encode(malformed, DottedVersion.option(DottedVersion.fromString("1")));
    assertThat(assertThrows(SerializationException.class, () -> decode(bytes)))
        .hasMessageThat()
        .contains("dotted version memo value");
  }

  @Test
  public void textAndComponentAdmissionRejectBeforeNativeParsing() throws Exception {
    byte[] tooManyComponents = versionWire("1.2.3");
    var limited = new ObjectCodecs(registry(2).build());
    assertThrows(
        SerializationException.class,
        () -> limited.deserializeMemoized(tooManyComponents, LIMITS.newAdmission()));
    byte[] tooMuchText = versionWire("1.internal." + "x".repeat(65536));
    var admission = LIMITS.newAdmission();
    assertThrows(
        SerializationException.class,
        () -> new ObjectCodecs(registry().build()).deserializeMemoized(tooMuchText, admission));
    assertThat(admission.snapshot().allocationBytes()).isEqualTo(0);
    DottedVersion large = DottedVersion.fromString("1.internal." + "x".repeat(65536));
    assertThrows(SerializationException.class, () -> encode(large));
  }

  @Test
  public void truncationBudgetsAndUnboundedEntryPointsRejectWithoutPublishing() throws Exception {
    byte[] bytes = encode(sourceBundle());
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(100000, 2, 64, 4096, 100000, 16L << 20),
            new SerializationLimits(100000, 1000, 2, 4096, 100000, 16L << 20),
            new SerializationLimits(100000, 1000, 64, 4096, 100000, 32))) {
      var admission = limits.newAdmission();
      assertThrows(
          SerializationException.class,
          () -> new ObjectCodecs(registry().build()).deserializeMemoized(bytes, admission));
      assertThat(admission.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
    }
    DottedVersion version = DottedVersion.fromString("1.2");
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(
        SerializationException.class, () -> unbounded.deserializeMemoized(encode(version)));
    assertThrows(
        SerializationException.class,
        () -> unbounded.serializeMemoized(DottedVersion.option(version)));
  }

  private static final class BundleCodec implements ObjectCodec<Bundle> {
    @Override
    public Class<Bundle> getEncodedClass() {
      return Bundle.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, Bundle value, CodedOutputStream out)
        throws SerializationException, IOException {
      c.serialize(value.first(), out);
      c.serialize(value.second(), out);
      c.serialize(value.shared(), out);
      c.serialize(value.separateWrapper(), out);
      c.serialize(value.separateVersionWrapper(), out);
      c.serialize(value.version(), out);
      c.serialize(value.separateVersion(), out);
      c.serialize(value.shortSpelling(), out);
    }

    @Override
    public Bundle deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      c.getDependency(Admission.class).reserveBytes(64);
      return new Bundle(
          (BuildOptions) c.deserialize(in),
          (BuildOptions) c.deserialize(in),
          (DottedVersion.Option) c.deserialize(in),
          (DottedVersion.Option) c.deserialize(in),
          (DottedVersion.Option) c.deserialize(in),
          (DottedVersion) c.deserialize(in),
          (DottedVersion) c.deserialize(in),
          (DottedVersion) c.deserialize(in));
    }
  }
}
