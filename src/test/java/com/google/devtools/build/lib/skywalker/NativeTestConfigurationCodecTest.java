// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.test.TestConfiguration;
import com.google.devtools.build.lib.analysis.test.TestConfiguration.TestOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.TestSize;
import com.google.devtools.build.lib.packages.TestTimeout;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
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
import java.time.Duration;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native field behavior and occurrence identity in one admitted local memo. */
@RunWith(JUnit4.class)
public final class NativeTestConfigurationCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(20000, 20000, 64, 65536, 100000, 16L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry,
        new NativeBuildOptionsCodec(ImmutableList.of(TestOptions.class), "ab".repeat(32), true));
    NativeTestConfigurationCodec.registerWith(registry);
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
    var output = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS)
        .serializeMemoizedToStream(value, output, 256);
    return output.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return operation(LIMITS).deserializeMemoized(bytes);
  }

  private static BuildOptions options(String... args) throws Exception {
    return BuildOptions.of(ImmutableList.of(TestOptions.class), args);
  }

  private static void set(TestOptions options, String name, Object value) {
    OptionsParser.getOptionDefinitionByName(TestOptions.class, name).setValue(options, value);
  }

  @Test
  public void nativeDefaultsAndOverridesPreserveEveryBehaviorAndResourceOrdering()
      throws Exception {
    for (BuildOptions options :
        ImmutableList.of(
            options(),
            options(
                "--test_timeout=10,20,30,40",
                "--default_test_resources=cpu=1,2,3,4",
                "--default_test_resources=memory=5",
                "--default_test_resources=cpu=9,8,7,6",
                "--test_filter=case",
                "--test_runner_fail_fast",
                "--cache_test_results=no",
                "--test_arg=first",
                "--test_arg=second",
                "--test_sharding_strategy=forced=3",
                "--runs_per_test=2",
                "--runs_per_test=//pkg:special@5",
                "--runs_per_test_detects_flakes",
                "--experimental_cancel_concurrent_tests=on_passed",
                "--experimental_fetch_all_coverage_outputs",
                "--incompatible_exclusive_test_sandboxed",
                "--experimental_split_coverage_postprocessing",
                "--zip_undeclared_test_outputs",
                "--noallow_local_tests"))) {
      var source = new TestConfiguration(options);
      var restored = (TestConfiguration) decode(encode(source));
      assertThat(restored).isNotSameInstanceAs(source);
      assertThat(restored.shouldInclude()).isTrue();
      assertThat(restored.getTestTimeout())
          .containsExactlyEntriesIn(source.getTestTimeout())
          .inOrder();
      for (TestSize size : TestSize.values()) {
        assertThat(restored.getTestResources(size))
            .containsExactlyEntriesIn(source.getTestResources(size))
            .inOrder();
      }
      assertThat(restored.getTestFilter()).isEqualTo(source.getTestFilter());
      assertThat(restored.getTestRunnerFailFast()).isEqualTo(source.getTestRunnerFailFast());
      assertThat(restored.cacheTestResults()).isEqualTo(source.cacheTestResults());
      assertThat(restored.getTestArguments())
          .containsExactlyElementsIn(source.getTestArguments())
          .inOrder();
      assertThat(restored.testShardingStrategy().getClass())
          .isEqualTo(source.testShardingStrategy().getClass());
      for (int declaredShards : new int[] {0, 1, 8}) {
        assertThat(restored.testShardingStrategy().getNumberOfShards(declaredShards))
            .isEqualTo(source.testShardingStrategy().getNumberOfShards(declaredShards));
      }
      assertThat(restored.getCoverageSupport()).isEqualTo(source.getCoverageSupport());
      for (String label : ImmutableList.of("//pkg:special", "//other:ordinary")) {
        assertThat(restored.getRunsPerTestForLabel(Label.parseCanonicalUnchecked(label)))
            .isEqualTo(source.getRunsPerTestForLabel(Label.parseCanonicalUnchecked(label)));
      }
      assertThat(restored.runsPerTestDetectsFlakes()).isEqualTo(source.runsPerTestDetectsFlakes());
      assertThat(restored.cancelConcurrentTests()).isEqualTo(source.cancelConcurrentTests());
      assertThat(restored.fetchAllCoverageOutputs()).isEqualTo(source.fetchAllCoverageOutputs());
      assertThat(restored.incompatibleExclusiveTestSandboxed())
          .isEqualTo(source.incompatibleExclusiveTestSandboxed());
      assertThat(restored.splitCoveragePostProcessing())
          .isEqualTo(source.splitCoveragePostProcessing());
      assertThat(restored.getZipUndeclaredTestOutputs())
          .isEqualTo(source.getZipUndeclaredTestOutputs());
      assertThat(restored.allowLocalTests()).isEqualTo(source.allowLocalTests());
    }
  }

  @Test
  public void sharedOptionsAndDistinctNativeCopiedMapsKeepTheirOccurrences() throws Exception {
    BuildOptions options = options("--default_test_resources=cpu=2");
    var first = new TestConfiguration(options);
    var second = new TestConfiguration(options);
    assertThat(options.get(TestOptions.class).getTestTimeout()).isNotInstanceOf(ImmutableMap.class);
    assertThat(first.getTestTimeout()).isNotSameInstanceAs(second.getTestTimeout());
    var restored = (Object[]) decode(encode(new Object[] {options, first, second, first}));
    var build = (BuildOptions) restored[0];
    var a = (TestConfiguration) restored[1];
    var b = (TestConfiguration) restored[2];
    assertThat(a).isSameInstanceAs(restored[3]);
    assertThat(a).isNotSameInstanceAs(b);
    assertThat(a.optionsForSerialization()).isSameInstanceAs(build.get(TestOptions.class));
    assertThat(b.optionsForSerialization()).isSameInstanceAs(a.optionsForSerialization());
    assertThat(a.getTestTimeout())
        .isNotSameInstanceAs(build.get(TestOptions.class).getTestTimeout());
    assertThat(a.getTestTimeout()).isNotSameInstanceAs(b.getTestTimeout());
    assertThat(a.testResourcesForSerialization())
        .isNotSameInstanceAs(b.testResourcesForSerialization());
    for (TestSize size : TestSize.values()) {
      assertThat(a.getTestResources(size)).isNotSameInstanceAs(b.getTestResources(size));
    }
  }

  @Test
  public void actualImmutableOptionsTimeoutMapAliasesTheMaterializedFieldInEitherOrder()
      throws Exception {
    BuildOptions options = options();
    set(
        options.get(TestOptions.class),
        "test_timeout",
        ImmutableMap.copyOf(options.get(TestOptions.class).getTestTimeout()));
    var value = new TestConfiguration(options);
    assertThat(value.getTestTimeout())
        .isSameInstanceAs(options.get(TestOptions.class).getTestTimeout());
    for (Object[] input :
        ImmutableList.of(new Object[] {options, value}, new Object[] {value, options})) {
      Object[] restored = (Object[]) decode(encode(input));
      int valueIndex = input[0] instanceof TestConfiguration ? 0 : 1;
      var fragment = (TestConfiguration) restored[valueIndex];
      var build = (BuildOptions) restored[1 - valueIndex];
      assertThat(fragment.optionsForSerialization()).isSameInstanceAs(build.get(TestOptions.class));
      assertThat(fragment.getTestTimeout())
          .isSameInstanceAs(build.get(TestOptions.class).getTestTimeout());
    }
  }

  @Test
  public void ordinaryLeafMapCanContainAKeyWhoseOptionsContainAnIndependentMap() throws Exception {
    BuildOptions options = options();
    set(
        options.get(TestOptions.class),
        "test_timeout",
        ImmutableMap.copyOf(options.get(TestOptions.class).getTestTimeout()));
    var key =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//pkg:test"))
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .build();
    var source = ImmutableMap.of("native-key", key);
    assertThat((ImmutableMap<?, ?>) decode(encode(source))).isEqualTo(source);
  }

  @Test
  public void materializedMapsAreNotRecomputedFromLaterOptionsState() throws Exception {
    BuildOptions options = options("--test_timeout=11", "--default_test_resources=cpu=2");
    var value = new TestConfiguration(options);
    set(
        options.get(TestOptions.class),
        "test_timeout",
        ImmutableMap.of(TestTimeout.SHORT, Duration.ofSeconds(99)));
    set(options.get(TestOptions.class), "default_test_resources", ImmutableList.of());
    set(options.get(TestOptions.class), "test_filter", "after-construction");
    var restored = (TestConfiguration) decode(encode(value));
    assertThat(restored.getTestTimeout())
        .containsExactlyEntriesIn(value.getTestTimeout())
        .inOrder();
    assertThat(restored.optionsForSerialization().getTestTimeout())
        .containsExactly(TestTimeout.SHORT, Duration.ofSeconds(99));
    assertThat(restored.optionsForSerialization().getTestResources()).isEmpty();
    for (TestSize size : TestSize.values()) {
      assertThat(restored.getTestResources(size)).containsExactly("cpu", 2.0);
    }
    assertThat(restored.getTestFilter()).isEqualTo("after-construction");
  }

  @Test
  public void excludedFragmentRetainsNullAndNativeEmptyState() throws Exception {
    var excluded = new TestConfiguration(BuildOptions.builder().build());
    var restored = (TestConfiguration) decode(encode(excluded));
    assertThat(restored.shouldInclude()).isFalse();
    assertThat(restored.optionsForSerialization()).isNull();
    assertThat(restored.getTestTimeout()).isNull();
    assertThat(restored.testResourcesForSerialization()).isEmpty();
    for (TestSize size : TestSize.values()) {
      assertThat(restored.getTestResources(size)).isEmpty();
    }
    assertThrows(NullPointerException.class, restored::getTestFilter);
  }

  @Test
  public void sharedAndDistinctResourceMapsAndFloatingPointBitsSurvive() throws Exception {
    var shared = ImmutableMap.of("cpu", Double.longBitsToDouble(0x8000000000000000L));
    var equalButDistinct = ImmutableMap.of("cpu", -0.0);
    var resources =
        ImmutableMap.of(
            TestSize.SMALL,
            shared,
            TestSize.MEDIUM,
            shared,
            TestSize.LARGE,
            equalButDistinct,
            TestSize.ENORMOUS,
            ImmutableMap.<String, Double>of());
    var source =
        TestConfiguration.fromSerialization(
            options().get(TestOptions.class),
            ImmutableMap.of(TestTimeout.SHORT, Duration.ofSeconds(-2, 9)),
            true,
            resources);
    var restored = (TestConfiguration) decode(encode(source));
    assertThat(restored.getTestResources(TestSize.SMALL))
        .isSameInstanceAs(restored.getTestResources(TestSize.MEDIUM));
    assertThat(restored.getTestResources(TestSize.SMALL))
        .isNotSameInstanceAs(restored.getTestResources(TestSize.LARGE));
    assertThat(Double.doubleToRawLongBits(restored.getTestResources(TestSize.SMALL).get("cpu")))
        .isEqualTo(0x8000000000000000L);
    assertThat(restored.getTestTimeout().get(TestTimeout.SHORT))
        .isEqualTo(Duration.ofSeconds(-2, 9));
  }

  private record Forgotten(
      byte[] bytes,
      WeakReference<TestConfiguration> fragment,
      WeakReference<TestOptions> options,
      WeakReference<BuildOptions> buildOptions) {}

  private Forgotten forget() throws Exception {
    BuildOptions options = options("--test_filter=detached", "--default_test_resources=cpu=3");
    var fragment = new TestConfiguration(options);
    return new Forgotten(
        encode(new Object[] {options, fragment}),
        new WeakReference<>(fragment),
        new WeakReference<>(options.get(TestOptions.class)),
        new WeakReference<>(options));
  }

  @Test
  public void freshMemoRestoresAfterOriginalFragmentOptionsAndBuildOptionsAreCollected()
      throws Exception {
    Forgotten record = forget();
    GcFinalization.awaitClear(record.fragment());
    GcFinalization.awaitClear(record.options());
    GcFinalization.awaitClear(record.buildOptions());
    var restored = (Object[]) decode(record.bytes());
    var fragment = (TestConfiguration) restored[1];
    assertThat(fragment.optionsForSerialization())
        .isSameInstanceAs(((BuildOptions) restored[0]).get(TestOptions.class));
    assertThat(fragment.getTestFilter()).isEqualTo("detached");
    assertThat(fragment.getTestResources(TestSize.SMALL)).containsExactly("cpu", 3.0);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"})
  public void unsupportedClassesStatesAndRecursiveMapShapesFailExplicitly() throws Exception {
    BuildOptions options = options();
    assertThrows(SerializationException.class, () -> encode(new TestConfiguration(options) {}));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                TestConfiguration.fromSerialization(
                    null, ImmutableMap.of(), false, ImmutableMap.of())));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                TestConfiguration.fromSerialization(
                    options.get(TestOptions.class), null, true, ImmutableMap.of())));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                TestConfiguration.fromSerialization(
                    options.get(TestOptions.class), ImmutableMap.of(), false, ImmutableMap.of())));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                TestConfiguration.fromSerialization(
                    options.get(TestOptions.class),
                    (ImmutableMap) ImmutableMap.of(TestTimeout.SHORT, "wrong"),
                    true,
                    ImmutableMap.of())));
    assertThrows(SerializationException.class, () -> encode(ImmutableSortedMap.of("x", 1.0)));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                ImmutableMap.of(
                    TestSize.SMALL,
                    ImmutableMap.of(TestSize.MEDIUM, ImmutableMap.of("cpu", 1.0)))));
    assertThrows(
        SerializationException.class,
        () -> encode(ImmutableMap.of(ImmutableMap.of("recursive-key", 1.0), "value")));
  }

  @Test
  public void malformedFieldsAndFiniteMapWireTagsFailBeforePublication() throws Exception {
    var source = new TestConfiguration(options());
    for (Object field : ImmutableList.of("wrong-options", source.optionsForSerialization())) {
      var bad =
          registry()
              .add(
                  new ObjectCodec<TestConfiguration>() {
                    @Override
                    public Class<TestConfiguration> getEncodedClass() {
                      return TestConfiguration.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, TestConfiguration value, CodedOutputStream out)
                        throws IOException, SerializationException {
                      c.serialize(field, out);
                      c.serialize(value.getTestTimeout(), out);
                      out.writeRawByte(2);
                      c.serialize(value.testResourcesForSerialization(), out);
                    }

                    @Override
                    public TestConfiguration deserialize(
                        DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(SerializationException.class, () -> decode(encode(bad, source)));
    }
    for (int shape : new int[] {0, 5, 3}) {
      var bad =
          registry()
              .add(
                  new ObjectCodec<ImmutableMap>() {
                    @Override
                    public Class<ImmutableMap> getEncodedClass() {
                      return ImmutableMap.class;
                    }

                    @Override
                    public boolean autoRegister() {
                      return false;
                    }

                    @Override
                    public void serialize(
                        SerializationContext c, ImmutableMap value, CodedOutputStream out)
                        throws IOException, SerializationException {
                      out.writeUInt32NoTag(shape);
                      out.writeUInt32NoTag(1);
                      c.serialize("wrong-key", out);
                      c.serialize("wrong-value", out);
                    }

                    @Override
                    public ImmutableMap deserialize(DeserializationContext c, CodedInputStream in) {
                      throw new AssertionError("writer only");
                    }
                  });
      assertThrows(
          SerializationException.class, () -> decode(encode(bad, ImmutableMap.of("x", "y"))));
    }
  }

  @Test
  public void malformedDurationEnumTruncationAndTrailingBytesFailClosed() throws Exception {
    var durationWriter =
        registry()
            .add(
                new ObjectCodec<Duration>() {
                  @Override
                  public Class<Duration> getEncodedClass() {
                    return Duration.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, Duration value, CodedOutputStream out)
                      throws IOException {
                    out.writeInt64NoTag(1);
                    out.writeUInt32NoTag(1000000000);
                  }

                  @Override
                  public Duration deserialize(DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    assertThrows(
        SerializationException.class, () -> decode(encode(durationWriter, Duration.ofSeconds(1))));
    var enumWriter =
        registry()
            .add(
                new ObjectCodec<TestTimeout>() {
                  @Override
                  public Class<TestTimeout> getEncodedClass() {
                    return TestTimeout.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, TestTimeout value, CodedOutputStream out)
                      throws IOException {
                    out.writeUInt32NoTag(4);
                  }

                  @Override
                  public TestTimeout deserialize(DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    assertThrows(SerializationException.class, () -> decode(encode(enumWriter, TestTimeout.SHORT)));
    byte[] bytes = encode(new TestConfiguration(options()));
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
  }

  @Test
  public void declaredLimitsAndMandatoryAdmissionApplyToSharedAliasesToo() throws Exception {
    BuildOptions options = options("--default_test_resources=cpu=2");
    var source = new TestConfiguration(options);
    byte[] bytes = encode(new Object[] {options, source, source});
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
