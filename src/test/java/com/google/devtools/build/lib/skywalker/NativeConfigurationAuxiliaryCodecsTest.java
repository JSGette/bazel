// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.CommandLineLimits;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FeatureSet;
import com.google.devtools.build.lib.analysis.config.OutputDirectories;
import com.google.devtools.build.lib.analysis.config.OutputDirectories.SerializationData;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.common.options.OptionDefinition;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Comparator;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native output roots and cached feature/limit snapshots independent of changed options. */
@RunWith(JUnit4.class)
public final class NativeConfigurationAuxiliaryCodecsTest extends BuildViewTestCase {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(10000, 10000, 64, 65536, 100000, 8L << 20);

  private ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), "b".repeat(64)));
    NativeActionEnvironmentCodec.registerWith(registry);
    NativeConfigurationAuxiliaryCodecs.registerWith(
        registry, getTargetConfiguration().getDirectories());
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

  @Test
  public void nativeDirectoriesPreserveUnmergedRootsAndCachedMergeFlagAfterOptionMutation()
      throws Exception {
    for (boolean merge : new boolean[] {false, true}) {
      useConfiguration(
          "--incompatible_merge_genfiles_directory=" + merge, "--compilation_mode=opt");
      var config = getTargetConfiguration();
      var source = config.getOutputDirectoriesForSerialization();
      var data = source.serializationData();
      assertThat(data.mergeGenfilesDirectory()).isEqualTo(merge);
      assertThat(data.binDirectory()).isEqualTo(config.getBinDirectory());
      assertThat(data.genfilesDirectory()).isNotEqualTo(data.binDirectory());
      assertThat(config.getGenfilesDirectory())
          .isEqualTo(merge ? data.binDirectory() : data.genfilesDirectory());
      OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
          .filter(option -> option.getOptionName().equals("incompatible_merge_genfiles_directory"))
          .findFirst()
          .orElseThrow()
          .setValue(config.getOptions().get(CoreOptions.class), !merge);
      var copy = OutputDirectories.fromSerialization(data);
      Object[] restored =
          (Object[])
              decode(
                  encode(
                      new Object[] {
                        source, copy, source, data.binDirectory(), data.genfilesDirectory()
                      }));
      var first = (OutputDirectories) restored[0];
      assertThat(first.serializationData()).isEqualTo(data);
      assertThat(first.serializationData().directories()).isSameInstanceAs(config.getDirectories());
      assertThat(first).isSameInstanceAs(restored[2]);
      assertThat(first).isNotSameInstanceAs(restored[1]);
      assertThat(first.serializationData().binDirectory()).isSameInstanceAs(restored[3]);
      assertThat(first.serializationData().genfilesDirectory()).isSameInstanceAs(restored[4]);
    }
  }

  @Test
  public void nativeFeatureParsingOrderConstantsAndSharedSetOccurrencesRemainExact()
      throws Exception {
    FeatureSet first = FeatureSet.parse(ImmutableList.of("z", "a", "-z", "no_layering_check"));
    FeatureSet equal = new FeatureSet(first.on(), first.off());
    FeatureSet separate = FeatureSet.parse(ImmutableList.of("z", "a", "-z", "no_layering_check"));
    var restored =
        (Object[])
            decode(
                encode(
                    new Object[] {
                      first, equal, separate, first.on(), first.off(), first, FeatureSet.EMPTY
                    }));
    var decoded = (FeatureSet) restored[0];
    assertThat(decoded).isEqualTo(first);
    assertThat(decoded.on()).containsExactly("a").inOrder();
    assertThat(decoded.off()).containsExactly("layering_check", "z").inOrder();
    assertThat(decoded.on()).isInstanceOf(ImmutableSortedSet.class);
    assertThat(decoded.on()).isSameInstanceAs(((FeatureSet) restored[1]).on());
    assertThat(decoded.off()).isSameInstanceAs(((FeatureSet) restored[1]).off());
    assertThat(decoded.off()).isNotSameInstanceAs(((FeatureSet) restored[2]).off());
    assertThat(decoded.on()).isSameInstanceAs(restored[3]);
    assertThat(decoded.off()).isSameInstanceAs(restored[4]);
    assertThat(decoded).isSameInstanceAs(restored[5]);
    assertThat(restored[6]).isSameInstanceAs(FeatureSet.EMPTY);
  }

  @Test
  public void limitsKeepNativeSignedRangeAndUnlimitedConstantWithoutCollapsingEqualWrappers()
      throws Exception {
    for (int value : new int[] {Integer.MIN_VALUE, -1, 0, 1, 10000, Integer.MAX_VALUE}) {
      var original = new CommandLineLimits(value);
      var restored =
          (Object[])
              decode(
                  encode(
                      new Object[] {
                        original,
                        new CommandLineLimits(value),
                        original,
                        CommandLineLimits.UNLIMITED
                      }));
      assertThat(((CommandLineLimits) restored[0]).maxLength).isEqualTo(value);
      assertThat(restored[0]).isNotSameInstanceAs(restored[1]);
      assertThat(restored[0]).isSameInstanceAs(restored[2]);
      assertThat(restored[3]).isSameInstanceAs(CommandLineLimits.UNLIMITED);
    }
  }

  private record Retired(byte[] bytes, WeakReference<FeatureSet> original) {}

  private Retired retireFeatures() throws Exception {
    var source = FeatureSet.parse(ImmutableList.of("feature-a", "feature-b", "-feature-c"));
    return new Retired(encode(source), new WeakReference<>(source));
  }

  @Test
  public void retiredFeatureWrapperCanBeCollectedAndDecodedWithAFreshOperation() throws Exception {
    Retired retired = retireFeatures();
    GcFinalization.awaitClear(retired.original());
    FeatureSet restored = (FeatureSet) decode(retired.bytes());
    assertThat(restored.on()).containsExactly("feature-a", "feature-b");
    assertThat(restored.off()).containsExactly("feature-c");
  }

  @Test
  public void featureTypeOrderingOverlapAndLimitSubclassesFailClosed() {
    assertThrows(
        SerializationException.class,
        () -> encode(new FeatureSet(ImmutableSet.of("same"), ImmutableSet.of("same"))));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                new FeatureSet(
                    ImmutableSortedSet.orderedBy(Comparator.<String>reverseOrder())
                        .add("a", "b")
                        .build(),
                    ImmutableSet.of())));
    assertThrows(SerializationException.class, () -> encode(new CommandLineLimits(123) {}));
  }

  private record DirectoryWire(Object mnemonic, SerializationData data, int flags)
      implements ObjectCodec<OutputDirectories> {
    @Override
    public Class<OutputDirectories> getEncodedClass() {
      return OutputDirectories.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, OutputDirectories unused, CodedOutputStream out)
        throws SerializationException, IOException {
      c.serialize(mnemonic, out);
      c.serialize(data.outputDirectory(), out);
      c.serialize(data.binDirectory(), out);
      c.serialize(data.genfilesDirectory(), out);
      c.serialize(data.testlogsDirectory(), out);
      out.writeUInt32NoTag(flags);
    }

    @Override
    public OutputDirectories deserialize(DeserializationContext c, CodedInputStream in) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  public void malformedDirectoryTypesFlagsAndForeignRuntimeFailClosed() throws Exception {
    var source = getTargetConfiguration().getOutputDirectoriesForSerialization();
    var data = source.serializationData();
    for (DirectoryWire wire :
        new DirectoryWire[] {
          new DirectoryWire(data.binDirectory(), data, 0),
          new DirectoryWire(data.mnemonic(), data, 2),
          new DirectoryWire(data.mnemonic(), data, -1)
        }) {
      byte[] bytes = encode(registry().add(wire), source);
      assertThrows(SerializationException.class, () -> decode(bytes));
    }
    BlazeDirectories foreign =
        new BlazeDirectories(
            data.directories().getServerDirectories(), data.directories().getWorkspace(), "bazel");
    var wrong =
        OutputDirectories.fromSerialization(
            new SerializationData(
                foreign,
                data.mnemonic(),
                data.outputDirectory(),
                data.binDirectory(),
                data.genfilesDirectory(),
                data.testlogsDirectory(),
                data.mergeGenfilesDirectory()));
    assertThrows(SerializationException.class, () -> encode(wrong));
  }

  @Test
  public void boundedOperationsRefuseBeforeUnadmittedDirectoryAndSetRestoration() throws Exception {
    var source = getTargetConfiguration().getOutputDirectoriesForSerialization();
    byte[] bytes = encode(source);
    for (SerializationLimits limit :
        new SerializationLimits[] {
          new SerializationLimits(1, 100, 64, 65536, 100000, 1 << 20),
          new SerializationLimits(10000, 10000, 64, 65536, 100000, 32)
        }) {
      assertThrows(
          SerializationException.class,
          () ->
              NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limit)
                  .deserializeMemoized(bytes));
    }
    assertThrows(
        SerializationException.class,
        () -> new ObjectCodecs(registry().build()).deserializeMemoized(bytes));
  }
}
