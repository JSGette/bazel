// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.rules.proto.ProtoConfiguration;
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
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact native cached lists and options, including shared and equal-but-distinct occurrences. */
@RunWith(JUnit4.class)
public final class NativeProtoConfigurationCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 100000, 16L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry registry(boolean wrongList) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry,
        new NativeBuildOptionsCodec(
            ImmutableList.of(ProtoConfiguration.Options.class), "c".repeat(64), true));
    registry.add(new BundleCodec());
    if (wrongList) {
      registry.add(new WrongListCodec());
    } else {
      NativeProtoConfigurationCodec.registerWith(registry);
    }
    return registry.build();
  }

  private byte[] encode(Object value) throws SerializationException {
    return encode(value, false);
  }

  private byte[] encode(Object value, boolean wrongList) throws SerializationException {
    var bytes = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry(wrongList), fileSystem, LIMITS)
        .serializeMemoizedToStream(value, bytes, 256);
    return bytes.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry(false), fileSystem, LIMITS)
        .deserializeMemoized(bytes);
  }

  private static BuildOptions options() throws Exception {
    return BuildOptions.of(
        ImmutableList.of(ProtoConfiguration.Options.class),
        "--protocopt=--encode=first",
        "--protocopt=--decode=second",
        "--experimental_proto_descriptor_sets_include_source_info",
        "--proto_compiler=//tools:compiler",
        "--proto_toolchain_for_java=",
        "--proto_toolchain_for_cc=//tools:cc",
        "--strict_proto_deps=warn",
        "--strict_public_imports=error",
        "--cc_proto_library_header_suffixes=.h,.inc",
        "--cc_proto_library_source_suffixes=.cc,.cpp");
  }

  @Test
  public void nativeMaterializedBehaviorAndFullOptionsSurviveFreshReader() throws Exception {
    var original = new ProtoConfiguration(options());
    var restored = (ProtoConfiguration) decode(encode(original));
    assertThat(restored).isNotSameInstanceAs(original);
    assertThat(restored.optionsForSerialization()).isEqualTo(original.optionsForSerialization());
    assertThat(restored.optionsForSerialization())
        .isNotSameInstanceAs(original.optionsForSerialization());
    assertThat(restored.protocOptsForStarlark()).isEqualTo(original.protocOptsForStarlark());
    assertThat(restored.ccProtoLibraryHeaderSuffixesForStarlark())
        .isEqualTo(original.ccProtoLibraryHeaderSuffixesForStarlark());
    assertThat(restored.ccProtoLibrarySourceSuffixesForStarlark())
        .isEqualTo(original.ccProtoLibrarySourceSuffixesForStarlark());
    assertThat(restored.experimentalProtoDescriptorSetsIncludeSourceInfo()).isTrue();
    assertThat(restored.protoCompiler()).isEqualTo(original.protoCompiler());
    assertThat(restored.protoToolchainForJava()).isNull();
    assertThat(restored.protoToolchainForJavaLite())
        .isEqualTo(original.protoToolchainForJavaLite());
    assertThat(restored.protoToolchainForCc()).isEqualTo(original.protoToolchainForCc());
  }

  private record Bundle(
      BuildOptions options,
      ProtoConfiguration first,
      ProtoConfiguration second,
      ImmutableList<String> shared,
      ImmutableList<String> distinct) {}

  private static void setList(
      ProtoConfiguration.Options options, String name, ImmutableList<String> value) {
    var definition =
        OptionDefinition.getOptionDefinitions(ProtoConfiguration.Options.class).stream()
            .filter(field -> field.getOptionName().equals(name))
            .findFirst()
            .orElseThrow();
    definition.setValue(options, value);
  }

  private static Bundle aliasFixture() throws Exception {
    BuildOptions options = options();
    var nativeOptions = options.get(ProtoConfiguration.Options.class);
    var shared = ImmutableList.of(".first", ".second");
    var distinct = ImmutableList.copyOf(new ArrayList<>(shared));
    assertThat(distinct).isNotSameInstanceAs(shared);
    setList(nativeOptions, "protocopt", shared);
    setList(nativeOptions, "cc_proto_library_header_suffixes", shared);
    setList(nativeOptions, "cc_proto_library_source_suffixes", shared);
    var first = new ProtoConfiguration(options);
    // A later native construction can observe updated options while the first fragment keeps
    // its already materialized lists. Restoration must not reconstruct either from current options.
    setList(nativeOptions, "protocopt", distinct);
    setList(nativeOptions, "cc_proto_library_source_suffixes", distinct);
    var second = new ProtoConfiguration(options);
    return new Bundle(options, first, second, shared, distinct);
  }

  private static void assertAliases(Bundle restored) {
    var options = restored.options().get(ProtoConfiguration.Options.class);
    assertThat(restored.first().optionsForSerialization()).isSameInstanceAs(options);
    assertThat(restored.second().optionsForSerialization()).isSameInstanceAs(options);
    assertThat(restored.first().protocOptsForSerialization()).isSameInstanceAs(restored.shared());
    assertThat(restored.first().ccProtoLibraryHeaderSuffixesForStarlark())
        .isSameInstanceAs(restored.shared());
    assertThat(restored.first().ccProtoLibrarySourceSuffixesForStarlark())
        .isSameInstanceAs(restored.shared());
    assertThat(restored.second().protocOptsForSerialization())
        .isSameInstanceAs(restored.distinct());
    assertThat(restored.second().ccProtoLibraryHeaderSuffixesForStarlark())
        .isSameInstanceAs(restored.shared());
    assertThat(restored.second().ccProtoLibrarySourceSuffixesForStarlark())
        .isSameInstanceAs(restored.distinct());
    assertThat(options.getProtocOpts()).isSameInstanceAs(restored.distinct());
    assertThat(options.getCcProtoLibraryHeaderSuffixes()).isSameInstanceAs(restored.shared());
    assertThat(options.getCcProtoLibrarySourceSuffixes()).isSameInstanceAs(restored.distinct());
    assertThat(restored.shared()).isEqualTo(restored.distinct());
    assertThat(restored.shared()).isNotSameInstanceAs(restored.distinct());
  }

  @Test
  public void nativeCachedListsAndOptionsKeepExactCrossFieldAliases() throws Exception {
    Bundle original = aliasFixture();
    assertAliases(original);
    byte[] bytes = encode(original);
    for (int i = 0; i < 3; i++) {
      assertAliases((Bundle) decode(bytes));
    }
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<?>> originals) {}

  private Forgotten forgetOriginals() throws Exception {
    Bundle original = aliasFixture();
    return new Forgotten(
        encode(original),
        ImmutableList.of(
            new WeakReference<>(original.first()),
            new WeakReference<>(original.second()),
            new WeakReference<>(original.options()),
            new WeakReference<>(original.first().optionsForSerialization()),
            new WeakReference<>(original.shared()),
            new WeakReference<>(original.distinct())));
  }

  @Test
  public void originalFragmentsOptionsAndListOccurrencesCollectBeforeHydration() throws Exception {
    Forgotten forgotten = forgetOriginals();
    for (var reference : forgotten.originals()) {
      GcFinalization.awaitClear(reference);
    }
    assertAliases((Bundle) decode(forgotten.bytes()));
  }

  @Test
  public void wrongTypedListAndTruncatedRecordReject() throws Exception {
    var original = new ProtoConfiguration(options());
    var malformed = encode(original, true);
    assertThrows(SerializationException.class, () -> decode(malformed));
    byte[] bytes = encode(original);
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
  }

  private static final class UnsupportedProto extends ProtoConfiguration {
    UnsupportedProto(BuildOptions options) {
      super(options);
    }
  }

  @Test
  public void unsupportedSubclassAndUnboundedEntryPointReject() throws Exception {
    var options = options();
    assertThrows(SerializationException.class, () -> encode(new UnsupportedProto(options)));
    var codecs = new ObjectCodecs(registry(false));
    assertThrows(
        SerializationException.class,
        () -> codecs.serializeMemoized(new ProtoConfiguration(options)));
  }

  @Test
  public void memoAndAllocationLimitsRejectBeforeUnadmittedRestoration() throws Exception {
    byte[] bytes = encode(aliasFixture());
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(100000, 1, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 65536, 100000, 8))) {
      assertThrows(
          SerializationException.class,
          () ->
              NativeAnalysisObjectCodecs.operation(registry(false), fileSystem, limits)
                  .deserializeMemoized(bytes));
    }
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
    public void serialize(SerializationContext context, Bundle value, CodedOutputStream out)
        throws SerializationException, IOException {
      context.serialize(value.options(), out);
      context.serialize(value.first(), out);
      context.serialize(value.second(), out);
      context.serialize(value.shared(), out);
      context.serialize(value.distinct(), out);
    }

    @Override
    public Bundle deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      admission(context).reserveBytes(40);
      return new Bundle(
          read(context, in, BuildOptions.class),
          read(context, in, ProtoConfiguration.class),
          read(context, in, ProtoConfiguration.class),
          checkedList(read(context, in, ImmutableList.class), String.class),
          checkedList(read(context, in, ImmutableList.class), String.class));
    }
  }

  private static final class WrongListCodec implements ObjectCodec<ProtoConfiguration> {
    @Override
    public Class<ProtoConfiguration> getEncodedClass() {
      return ProtoConfiguration.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, ProtoConfiguration value, CodedOutputStream out)
        throws SerializationException, IOException {
      context.serialize(value.optionsForSerialization(), out);
      context.serialize(
          value.optionsForSerialization(), out); // Valid memo reference, wrong field type.
    }

    @Override
    public ProtoConfiguration deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      return new NativeProtoConfigurationCodec().deserialize(context, in);
    }
  }
}
