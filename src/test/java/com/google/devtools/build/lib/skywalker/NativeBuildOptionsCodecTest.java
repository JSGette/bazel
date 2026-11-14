// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.ShellConfiguration;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.config.OptionsDiff;
import com.google.devtools.build.lib.analysis.config.PerLabelOptions;
import com.google.devtools.build.lib.analysis.config.RunUnder;
import com.google.devtools.build.lib.analysis.test.TestConfiguration.TestOptions;
import com.google.devtools.build.lib.analysis.test.TestShardingStrategy;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.TestTimeout;
import com.google.devtools.build.lib.rules.java.JavaOptions;
import com.google.devtools.build.lib.skyframe.config.PlatformMappingKey;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.util.RegexFilter;
import com.google.devtools.build.lib.util.StringEncoding;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.common.options.Option;
import com.google.devtools.common.options.OptionDefinition;
import com.google.devtools.common.options.OptionDocumentationCategory;
import com.google.devtools.common.options.OptionEffectTag;
import com.google.devtools.common.options.OptionMetadataTag;
import com.google.devtools.common.options.OptionsClass;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import net.starlark.java.eval.StarlarkInt;
import net.starlark.java.eval.StarlarkList;
import net.starlark.java.eval.Tuple;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Full typed configurations; no AutoRegistry, live baseline, remote service, or checksum map. */
@RunWith(JUnit4.class)
public final class NativeBuildOptionsCodecTest {
  @OptionsClass
  public abstract static class ShardingOptions extends FragmentOptions {
    @Option(
        name = "codec_test_sharding",
        defaultValue = "explicit",
        converter = TestShardingStrategy.ShardingStrategyConverter.class,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Finite sharding wire-shape fixture.")
    public abstract TestShardingStrategy getSharding();
  }

  @OptionsClass
  public abstract static class MapOptions extends FragmentOptions {
    @Option(
        name = "codec_test_timeout",
        defaultValue = "-1",
        converter = TestTimeout.TestTimeoutConverter.class,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Finite native timeout map fixture.")
    public abstract Map<TestTimeout, Duration> getTimeout();
  }

  @OptionsClass
  public abstract static class StringListOptions extends FragmentOptions {
    @Option(
        name = "codec_test_strings",
        defaultValue = "null",
        allowMultiple = true,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Finite string-list fixture.")
    public abstract List<String> getStrings();
  }

  private static final ImmutableList<Class<? extends FragmentOptions>> MINIMAL =
      ImmutableList.of(CoreOptions.class, PlatformOptions.class, TestOptions.class);
  private static final String RUNTIME_ID = "a".repeat(64);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 32, 32, 4096, 100000, 16L << 20);

  @Test
  public void allRealNativeDefaultAndExecFieldsRoundTripWithFreshReaders() throws Exception {
    var classes = BazelRuleClassProvider.create().getFragmentRegistry().getOptionsClasses();
    assertThat(classes.size()).isGreaterThan(8);
    var codec = new NativeBuildOptionsCodec(classes, RUNTIME_ID);
    for (boolean exec : new boolean[] {false, true}) {
      BuildOptions source =
          BuildOptions.of(
              classes,
              "--cpu=source_cpu",
              "--host_cpu=execution_cpu",
              "--compilation_mode=opt",
              "--action_env=SET=value",
              "--action_env=INHERIT",
              "--action_env==UNSET",
              "--define=key=value",
              "--test_arg=first",
              "--test_arg=second",
              "--platforms=//platform:target",
              "--extra_toolchains=//toolchain:extra",
              "--modify_execution_info=Genrule=+local",
              "--javacopt=-Xlint",
              "--copt=-O2",
              "--runs_per_test=//pkg/.*@3",
              "--ios_minimum_os=17.2.0",
              "--default_test_resources=memory=1,2,3,4",
              "--test_timeout=1,2,3,4");
      var builder = source.toBuilder();
      set(builder.getFragmentOptions(CoreOptions.class), "is exec configuration", exec);
      source = builder.build();
      byte[] encoded = encode(codec, source);
      for (int repeat = 0; repeat < 3; repeat++) {
        var fresh = new NativeBuildOptionsCodec(classes, RUNTIME_ID);
        BuildOptions decoded = decode(fresh, encoded);
        assertAllFields(source, decoded);
        assertThat(decoded).isNotSameInstanceAs(source);
        assertThat(decoded.get(CoreOptions.class).getIsExec()).isEqualTo(exec);
        assertThat(decoded.get(JavaOptions.class).getBytecodeOptimizers())
            .containsEntry("Proguard", null);
      }
    }
  }

  @Test
  public void emptyFragmentPresenceAndNullDefaultNondefaultFieldsRemainDistinct() throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    for (BuildOptions source :
        List.of(
            BuildOptions.of(ImmutableList.of()),
            BuildOptions.of(ImmutableList.of(CoreOptions.class)),
            BuildOptions.of(MINIMAL),
            BuildOptions.of(MINIMAL, "--test_filter=specific", "--platform_mappings=custom.map"))) {
      BuildOptions decoded =
          decode(new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID), encode(codec, source));
      assertAllFields(source, decoded);
      assertThat(decoded.getFragmentClasses())
          .containsExactlyElementsIn(source.getFragmentClasses());
    }
    assertThat(
            decode(codec, encode(codec, BuildOptions.of(MINIMAL)))
                .get(TestOptions.class)
                .getTestFilter())
        .isNull();
  }

  @Test
  public void everyNativeShardingStrategyPreservesItsExactKindAndBehavior() throws Exception {
    var classes = BazelRuleClassProvider.create().getFragmentRegistry().getOptionsClasses();
    for (String value :
        List.of("explicit", "disabled", "forced=0", "forced=7", "forced=2147483647")) {
      BuildOptions source = BuildOptions.of(classes, "--test_sharding_strategy=" + value);
      TestShardingStrategy original = source.get(TestOptions.class).getTestShardingStrategy();
      byte[] bytes = encode(new NativeBuildOptionsCodec(classes, RUNTIME_ID), source);
      for (int repeat = 0; repeat < 3; repeat++) {
        BuildOptions restored = decode(new NativeBuildOptionsCodec(classes, RUNTIME_ID), bytes);
        assertAllFields(source, restored);
        assertThat(restored).isEqualTo(source);
        TestShardingStrategy strategy = restored.get(TestOptions.class).getTestShardingStrategy();
        assertThat(strategy.getClass()).isEqualTo(original.getClass());
        assertThat(strategy.toString()).isEqualTo(original.toString());
        for (int declared : new int[] {-1, 0, 1, 19, Integer.MAX_VALUE}) {
          assertThat(strategy.getNumberOfShards(declared))
              .isEqualTo(original.getNumberOfShards(declared));
        }
        if (value.startsWith("forced=")) {
          // The native forced class deliberately has Object identity equality. Restoration must
          // preserve its data and behavior without adding a global interner or changing equals.
          assertThat(strategy).isNotSameInstanceAs(original);
          assertThat(strategy.equals(original)).isFalse();
        } else {
          assertThat(strategy).isSameInstanceAs(original);
        }
      }
    }
  }

  @Test
  public void malformedAndUnknownShardingStrategiesFailBeforePublication() throws Exception {
    ImmutableList<Class<? extends FragmentOptions>> classes =
        ImmutableList.of(ShardingOptions.class);
    var codec = new NativeBuildOptionsCodec(classes, RUNTIME_ID);
    var source = BuildOptions.of(classes);
    byte[] bytes = encode(codec, source);
    var in = CodedInputStream.newInstance(bytes);
    in.readUInt32(); // Explicit registry codec tag.
    assertThat(in.readUInt32()).isEqualTo(3); // Native options wire version.
    in.skipRawBytes(32); // Runtime-bound schema digest.
    assertThat(in.readUInt32()).isEqualTo(1); // One fragment.
    in.readUInt32(); // Explicit shared FragmentOptions codec tag.
    assertThat(in.readUInt32()).isEqualTo(3); // Leaf also carries its finite schema identity.
    in.skipRawBytes(32);
    assertThat(in.readUInt32()).isEqualTo(0); // Its finite schema id.
    assertThat(in.readUInt32()).isEqualTo(1); // One field.
    assertThat(in.readBool()).isTrue();
    in.readUInt32(); // Explicit auxiliary strategy codec tag in the SAME operation memo.
    int codeOffset = in.getTotalBytesRead();
    assertThat(in.readSInt32()).isEqualTo(-1);
    bytes[codeOffset] = 5; // Zigzag -3: neither an enum tag nor a forced count.
    assertThat(assertThrows(SerializationException.class, () -> decode(codec, bytes)))
        .hasMessageThat()
        .contains("Invalid native test sharding strategy code");

    var builder = source.toBuilder();
    set(
        builder.getFragmentOptions(ShardingOptions.class),
        "codec_test_sharding",
        (TestShardingStrategy) declared -> 7);
    assertThat(assertThrows(SerializationException.class, () -> encode(codec, builder.build())))
        .hasCauseThat()
        .hasMessageThat()
        .contains("Unsupported test sharding strategy");
    assertThrows(
        IllegalArgumentException.class,
        () -> TestShardingStrategy.fromSerializationCode(Integer.MIN_VALUE));
  }

  @Test
  public void sameOperationPreservesForcedStrategySharingAndExactNativeDiffFields()
      throws Exception {
    BuildOptions first =
        BuildOptions.of(MINIMAL, "--cpu=first", "--test_sharding_strategy=forced=7");
    var changed = first.toBuilder();
    set(changed.getFragmentOptions(CoreOptions.class), "cpu", "second");
    BuildOptions second = changed.build();
    BuildOptions third =
        BuildOptions.of(MINIMAL, "--cpu=third", "--test_sharding_strategy=forced=7");
    var source = new OptionsEnvelope(first, second, third);
    assertThat(first.get(TestOptions.class).getTestShardingStrategy())
        .isSameInstanceAs(second.get(TestOptions.class).getTestShardingStrategy());
    assertThat(first.get(TestOptions.class).getTestShardingStrategy())
        .isNotSameInstanceAs(third.get(TestOptions.class).getTestShardingStrategy());
    assertThat(first.get(TestOptions.class)).isEqualTo(second.get(TestOptions.class));
    assertThat(first.get(TestOptions.class)).isNotEqualTo(third.get(TestOptions.class));
    assertThat(diffNames(first, second)).containsExactly("cpu");
    assertThat(diffNames(first, third)).containsExactly("cpu", "test_sharding_strategy");

    var bytes = new ByteArrayOutputStream();
    envelopeCodecs().serializeMemoizedToStream(source, bytes, 256, LIMITS.newAdmission());
    for (int repeat = 0; repeat < 3; repeat++) {
      var restored =
          (OptionsEnvelope)
              envelopeCodecs().deserializeMemoized(bytes.toByteArray(), LIMITS.newAdmission());
      assertAllFields(first, restored.first());
      assertAllFields(second, restored.second());
      assertAllFields(third, restored.third());
      TestShardingStrategy one = restored.first().get(TestOptions.class).getTestShardingStrategy();
      assertThat(one)
          .isSameInstanceAs(restored.second().get(TestOptions.class).getTestShardingStrategy());
      assertThat(one)
          .isNotSameInstanceAs(restored.third().get(TestOptions.class).getTestShardingStrategy());
      assertThat(one).isNotSameInstanceAs(first.get(TestOptions.class).getTestShardingStrategy());
      assertThat(restored.first().get(TestOptions.class))
          .isEqualTo(restored.second().get(TestOptions.class));
      assertThat(restored.first().get(TestOptions.class))
          .isNotEqualTo(restored.third().get(TestOptions.class));
      assertThat(OptionsDiff.diff(restored.first(), restored.second()).getFirst().keySet())
          .containsExactlyElementsIn(OptionsDiff.diff(first, second).getFirst().keySet());
      assertThat(OptionsDiff.diff(restored.first(), restored.third()).getFirst().keySet())
          .containsExactlyElementsIn(OptionsDiff.diff(first, third).getFirst().keySet());
    }
  }

  private static List<String> diffNames(BuildOptions first, BuildOptions second) {
    return OptionsDiff.diff(first, second).getFirst().keySet().stream()
        .map(OptionDefinition::getOptionName)
        .toList();
  }

  private record OptionsEnvelope(BuildOptions first, BuildOptions second, BuildOptions third) {}

  private record SharedLeaves(
      BuildOptions first,
      BuildOptions second,
      FragmentOptions common,
      FragmentOptions distinct,
      PathFragment sharedPath,
      PathFragment distinctPath) {}

  private static ObjectCodecs sharedLeafCodecs() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    new NativeBuildOptionsCodec(
            ImmutableList.of(CoreOptions.class, ShellConfiguration.Options.class), RUNTIME_ID)
        .registerWith(registry);
    registry.add(
        new ObjectCodec<SharedLeaves>() {
          @Override
          public Class<SharedLeaves> getEncodedClass() {
            return SharedLeaves.class;
          }

          @Override
          public boolean autoRegister() {
            return false;
          }

          @Override
          public void serialize(
              SerializationContext context, SharedLeaves value, CodedOutputStream out)
              throws SerializationException, IOException {
            context.serialize(value.first(), out);
            context.serialize(value.second(), out);
            context.serialize(value.common(), out);
            context.serialize(value.distinct(), out);
            context.serialize(value.sharedPath(), out);
            context.serialize(value.distinctPath(), out);
          }

          @Override
          public SharedLeaves deserialize(DeserializationContext context, CodedInputStream in)
              throws SerializationException, IOException {
            context.getDependency(SerializationLimits.Admission.class).reserveBytes(64);
            return new SharedLeaves(
                (BuildOptions) context.deserialize(in),
                (BuildOptions) context.deserialize(in),
                (FragmentOptions) context.deserialize(in),
                (FragmentOptions) context.deserialize(in),
                (PathFragment) context.deserialize(in),
                (PathFragment) context.deserialize(in));
          }
        });
    return new ObjectCodecs(registry.build());
  }

  @Test
  public void sharedNativeOptionsAndPathsKeepOccurrenceIdentityAcrossConfigurations()
      throws Exception {
    BuildOptions first =
        BuildOptions.of(
            ImmutableList.of(CoreOptions.class, ShellConfiguration.Options.class),
            "--shell_executable=/bin/source-shell",
            "--allowed_cpu_values=a,z");
    CoreOptions common = first.get(CoreOptions.class);
    assertThat(common.getNormalized()).isNotSameInstanceAs(common);
    BuildOptions second =
        BuildOptions.builder()
            .addNormalizedFragmentOptionsForSerialization(common)
            .addNormalizedFragmentOptionsForSerialization(
                first.get(ShellConfiguration.Options.class))
            .build();
    assertThat(second.get(CoreOptions.class)).isSameInstanceAs(common);
    PathFragment path = first.get(ShellConfiguration.Options.class).getShellExecutable();
    PathFragment distinctPath = PathFragment.create(path.getPathString());
    assertThat(distinctPath).isEqualTo(path);
    assertThat(distinctPath).isNotSameInstanceAs(path);
    var source = new SharedLeaves(first, second, common, common.clone(), path, distinctPath);
    var output = new ByteArrayOutputStream();
    sharedLeafCodecs().serializeMemoizedToStream(source, output, 256, LIMITS.newAdmission());
    for (int repeat = 0; repeat < 3; repeat++) {
      var restored =
          (SharedLeaves)
              sharedLeafCodecs().deserializeMemoized(output.toByteArray(), LIMITS.newAdmission());
      assertThat(restored.first()).isNotSameInstanceAs(restored.second());
      assertThat(restored.first()).isEqualTo(first);
      assertThat(restored.second()).isEqualTo(second);
      assertThat(restored.first().get(CoreOptions.class)).isSameInstanceAs(restored.common());
      assertThat(restored.second().get(CoreOptions.class)).isSameInstanceAs(restored.common());
      assertThat(restored.distinct()).isEqualTo(restored.common());
      assertThat(restored.distinct()).isNotSameInstanceAs(restored.common());
      assertThat(restored.first().get(ShellConfiguration.Options.class))
          .isSameInstanceAs(restored.second().get(ShellConfiguration.Options.class));
      assertThat(restored.first().get(ShellConfiguration.Options.class).getShellExecutable())
          .isSameInstanceAs(restored.sharedPath());
      assertThat(restored.distinctPath()).isEqualTo(restored.sharedPath());
      assertThat(restored.distinctPath()).isNotSameInstanceAs(restored.sharedPath());
    }
  }

  @Test
  public void exactOptionsInsertionAndStandaloneLeafRejectUnnormalizedOrUnknownState()
      throws Exception {
    CoreOptions invalid = BuildOptions.of(MINIMAL).get(CoreOptions.class);
    invalid.setAllowedCpuValues(ImmutableList.of("z", "a", "z"));
    assertThrows(
        IllegalArgumentException.class,
        () -> BuildOptions.builder().addNormalizedFragmentOptionsForSerialization(invalid));
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    var output = new ByteArrayOutputStream();
    assertThrows(
        SerializationException.class,
        () -> codecs(codec).serializeMemoizedToStream(invalid, output, 256, LIMITS.newAdmission()));
    FragmentOptions unknown =
        BuildOptions.of(ImmutableList.of(ShellConfiguration.Options.class))
            .get(ShellConfiguration.Options.class);
    assertThrows(
        SerializationException.class,
        () ->
            codecs(codec)
                .serializeMemoizedToStream(
                    unknown, new ByteArrayOutputStream(), 256, LIMITS.newAdmission()));

    CoreOptions valid = BuildOptions.of(MINIMAL).get(CoreOptions.class);
    output.reset();
    codecs(codec).serializeMemoizedToStream(valid, output, 256, LIMITS.newAdmission());
    var foreign = new NativeBuildOptionsCodec(MINIMAL, "b".repeat(64));
    assertThrows(
        SerializationException.class,
        () -> codecs(foreign).deserializeMemoized(output.toByteArray(), LIMITS.newAdmission()));
    var restored =
        (CoreOptions)
            codecs(codec).deserializeMemoized(output.toByteArray(), LIMITS.newAdmission());
    assertThat(restored).isEqualTo(valid);
    assertThat(restored).isNotSameInstanceAs(valid);
  }

  @Test
  public void sharedTestMapsAreExplicitSchemaBoundAndValidateBeforeMemoDispatch() throws Exception {
    ImmutableList<Class<? extends FragmentOptions>> classes = ImmutableList.of(MapOptions.class);
    var inline = new NativeBuildOptionsCodec(classes, RUNTIME_ID);
    var shared = new NativeBuildOptionsCodec(classes, RUNTIME_ID, true);
    BuildOptions ordinary = BuildOptions.of(classes);
    assertThat(ordinary.get(MapOptions.class).getTimeout()).isNotInstanceOf(ImmutableMap.class);
    // Ordinary native EnumMap has the inline form in either mode; the formats remain distinct.
    assertAllFields(ordinary, decode(shared, encode(shared, ordinary)));
    assertThat(shared.formatId()).isNotEqualTo(inline.formatId());
    assertThrows(SerializationException.class, () -> decode(shared, encode(inline, ordinary)));
    assertThrows(SerializationException.class, () -> decode(inline, encode(shared, ordinary)));

    BuildOptions immutable = ordinary.clone();
    set(
        immutable.get(MapOptions.class),
        "codec_test_timeout",
        ImmutableMap.copyOf(ordinary.get(MapOptions.class).getTimeout()));
    assertAllFields(immutable, decode(inline, encode(inline, immutable)));
    // Opt-in requires the explicit audited map codec in the SAME registry, never a fallback.
    assertThrows(SerializationException.class, () -> encode(shared, immutable));

    set(
        immutable.get(MapOptions.class),
        "codec_test_timeout",
        ImmutableMap.of(TestTimeout.SHORT, "wrong declared duration"));
    assertThat(assertThrows(SerializationException.class, () -> encode(shared, immutable)))
        .hasMessageThat()
        .contains("Unexpected option runtime type");
  }

  @Test
  public void sharedStringListsValidateFiniteElementsAndMutableListsRemainInline()
      throws Exception {
    ImmutableList<Class<? extends FragmentOptions>> classes =
        ImmutableList.of(StringListOptions.class);
    var shared = new NativeBuildOptionsCodec(classes, RUNTIME_ID, true);
    BuildOptions source = BuildOptions.of(classes, "--codec_test_strings=one");
    set(source.get(StringListOptions.class), "codec_test_strings", new ArrayList<>(List.of("one")));
    assertAllFields(source, decode(shared, encode(shared, source)));
    set(source.get(StringListOptions.class), "codec_test_strings", ImmutableList.of("one"));
    assertThrows(SerializationException.class, () -> encode(shared, source)); // No shared handler.
    set(source.get(StringListOptions.class), "codec_test_strings", ImmutableList.of(17));
    assertThat(assertThrows(SerializationException.class, () -> encode(shared, source)))
        .hasMessageThat()
        .contains("string-list element");
    set(source.get(StringListOptions.class), "codec_test_strings", ImmutableList.of("one", "two"));
    var limited = new NativeBuildOptionsCodec(classes, RUNTIME_ID, 256, 1, true);
    assertThrows(SerializationException.class, () -> encode(limited, source));
  }

  private static ObjectCodecs envelopeCodecs() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID).registerWith(registry);
    registry.add(
        new ObjectCodec<OptionsEnvelope>() {
          @Override
          public Class<OptionsEnvelope> getEncodedClass() {
            return OptionsEnvelope.class;
          }

          @Override
          public boolean autoRegister() {
            return false;
          }

          @Override
          public void serialize(
              SerializationContext context, OptionsEnvelope value, CodedOutputStream out)
              throws SerializationException, IOException {
            context.serialize(value.first(), out);
            context.serialize(value.second(), out);
            context.serialize(value.third(), out);
          }

          @Override
          public OptionsEnvelope deserialize(DeserializationContext context, CodedInputStream in)
              throws SerializationException, IOException {
            return new OptionsEnvelope(
                (BuildOptions) context.deserialize(in),
                (BuildOptions) context.deserialize(in),
                (BuildOptions) context.deserialize(in));
          }
        });
    return new ObjectCodecs(registry.build());
  }

  @Test
  public void starlarkTypesAndUnsharedFreshConfigurationSurviveOriginalCollection()
      throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    Forgotten record = encodeAndForget(codec);
    GcFinalization.awaitClear(record.original());
    for (int i = 0; i < 3; i++) {
      BuildOptions restored =
          decode(new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID), record.bytes());
      assertThat(restored.checksum()).isEqualTo(record.checksum());
      assertThat(restored.getStarlarkOptions())
          .containsExactly(
              label("//flags:bool"), true,
              label("//flags:int"),
                  StarlarkInt.of(new BigInteger("123456789012345678901234567890")),
              label("//flags:java_int"), 12,
              label("//flags:label"), label("@@repo+module//pkg:target"),
              label("//flags:list"), ImmutableList.of("a", "b"),
              label("//flags:starlark_list"), StarlarkList.immutableOf("a", "b"),
              label("//flags:tuple"), Tuple.of("a", "b"),
              label("//flags:text"), StringEncoding.unicodeToInternal("non-default-雪-😀"));
      assertThat(
              StringEncoding.internalToUnicode(
                  (String) restored.getStarlarkOptions().get(label("//flags:text"))))
          .isEqualTo("non-default-雪-😀");
      assertThat(restored.getStarlarkOptions().get(label("//flags:int")))
          .isInstanceOf(StarlarkInt.class);
      assertThat(restored.getStarlarkOptions().get(label("//flags:java_int")))
          .isInstanceOf(Integer.class);
      assertThat(restored.getStarlarkOptions().get(label("//flags:starlark_list")))
          .isInstanceOf(StarlarkList.class);
      assertThat(restored.getStarlarkOptions().get(label("//flags:tuple")))
          .isInstanceOf(Tuple.class);
    }
  }

  @Test
  public void exactRegexUnionOriginalSpellingRunUnderAndMappingProvenanceSurvive()
      throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    var source = BuildOptions.of(MINIMAL);
    var builder = source.toBuilder();
    var core = builder.getFragmentOptions(CoreOptions.class);
    RegexFilter manual = new RegexFilter(List.of("a.*", "b,.*"), List.of("a/private/.*"));
    core.setInstrumentationFilter(manual);
    core.setRunUnder(new RunUnder.LabelRunUnder("", ImmutableList.of(), label("//run:under")));
    set(
        builder.getFragmentOptions(TestOptions.class),
        "runs_per_test",
        ImmutableList.of(new PerLabelOptions(manual, ImmutableList.of("2", "3,4"))));
    set(
        builder.getFragmentOptions(PlatformOptions.class),
        "platform_mappings",
        PlatformMappingKey.createExplicitlySet(PathFragment.create("platform_mappings")));
    BuildOptions input = builder.build();
    BuildOptions decoded = decode(codec, encode(codec, input));
    assertAllFields(input, decoded);
    assertThat(decoded.get(CoreOptions.class).getInstrumentationFilter().serializationData())
        .isEqualTo(manual.serializationData());
    assertThat(decoded.get(CoreOptions.class).getInstrumentationFilter().toOriginalString())
        .isNull();
    assertThat(decoded.get(PlatformOptions.class).getPlatformMappingKey())
        .isNotEqualTo(PlatformMappingKey.DEFAULT);
    assertThat(
            decoded
                .get(TestOptions.class)
                .getRunsPerTest()
                .get(0)
                .getRegexFilter()
                .serializationData())
        .isEqualTo(manual.serializationData());
    for (String path : List.of("a/public/x", "a/private/x", "b,zzz", "other")) {
      assertThat(decoded.get(CoreOptions.class).getInstrumentationFilter().isIncluded(path))
          .isEqualTo(manual.isIncluded(path));
    }
  }

  @Test
  public void schemaOrderIsDeterministicAndUnknownFragmentsCannotUseFallback() throws Exception {
    var reordered =
        new NativeBuildOptionsCodec(
            ImmutableList.of(TestOptions.class, CoreOptions.class, PlatformOptions.class),
            RUNTIME_ID);
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    assertThat(reordered.formatId()).isEqualTo(codec.formatId());
    assertThat(encode(reordered, BuildOptions.of(MINIMAL)))
        .isEqualTo(encode(codec, BuildOptions.of(MINIMAL)));
    var onlyCore = new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), RUNTIME_ID);
    assertThrows(SerializationException.class, () -> encode(onlyCore, BuildOptions.of(MINIMAL)));
    assertThrows(
        SerializationException.class,
        () -> decode(onlyCore, encode(codec, BuildOptions.of(MINIMAL))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new NativeBuildOptionsCodec(
                ImmutableList.of(CoreOptions.class, CoreOptions.class), RUNTIME_ID));
  }

  @Test
  public void differentPinnedRuntimeCannotRestoreEvenIdenticalOptionSchema() throws Exception {
    var first = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    var second = new NativeBuildOptionsCodec(MINIMAL, "b".repeat(64));
    assertThat(first.formatId()).isNotEqualTo(second.formatId());
    byte[] bytes = encode(first, BuildOptions.of(MINIMAL));
    assertThat(assertThrows(SerializationException.class, () -> decode(second, bytes)))
        .hasMessageThat()
        .contains("schema differs");
    assertThrows(IllegalArgumentException.class, () -> new NativeBuildOptionsCodec(MINIMAL, ""));
  }

  @Test
  public void nestedCharacterClassBombIsRejectedBeforeNativePatternParsing() throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    var builder = BuildOptions.of(MINIMAL).toBuilder();
    builder
        .getFragmentOptions(CoreOptions.class)
        .setInstrumentationFilter(
            RegexFilter.fromSerializationData(
                new RegexFilter.SerializationData("nested_probe", null, null)));
    byte[] bytes = encode(codec, builder.build());
    byte[] pattern = "nested_probe".getBytes(StandardCharsets.UTF_8);
    int at = indexOf(bytes, pattern);
    assertThat(at).isGreaterThan(0);
    assertThat(bytes[at - 1]).isEqualTo((byte) pattern.length);
    var modified = new ByteArrayOutputStream();
    modified.write(bytes, 0, at - 1);
    var out = CodedOutputStream.newInstance(modified);
    out.writeStringNoTag("[".repeat(64)); // Invalid syntax, and excessive recursive class openers.
    out.flush();
    modified.write(bytes, at + pattern.length, bytes.length - at - pattern.length);
    assertThat(
            assertThrows(SerializationException.class, () -> decode(codec, modified.toByteArray())))
        .hasMessageThat()
        .contains("structural delimiters");
    String nested = "[".repeat(40) + "x" + "]".repeat(40);
    builder
        .getFragmentOptions(CoreOptions.class)
        .setInstrumentationFilter(
            RegexFilter.fromSerializationData(
                new RegexFilter.SerializationData(nested, null, null)));
    assertThat(assertThrows(SerializationException.class, () -> encode(codec, builder.build())))
        .hasMessageThat()
        .contains("structural delimiters");
  }

  @Test
  public void limitsRejectUnsupportedValuesCyclesAndOversizedTextBeforeFingerprinting()
      throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID, 256, 8);
    // Use an empty fragment set so this test's tiny collection limit tests the values themselves.
    assertThrows(
        SerializationException.class,
        () -> encode(codec, BuildOptions.of(ImmutableMap.of(label("//flags:x"), new Object()))));
    var cycle = new ArrayList<Object>();
    cycle.add(cycle);
    assertThrows(
        SerializationException.class,
        () -> encode(codec, BuildOptions.of(ImmutableMap.of(label("//flags:x"), cycle))));
    assertThrows(
        SerializationException.class,
        () -> encode(codec, BuildOptions.of(ImmutableMap.of(label("//flags:x"), "x".repeat(257)))));
    assertThrows(
        SerializationException.class,
        () -> encode(codec, BuildOptions.of(ImmutableMap.of(label("//flags:x"), "bad\ud800"))));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                codec,
                BuildOptions.of(
                    ImmutableMap.of(label("//flags:x"), List.of(1, 2, 3, 4, 5, 6, 7, 8, 9)))));
  }

  @Test
  public void corruptionSchemaChecksumTruncationAndLengthBombFailClosed() throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    BuildOptions source = BuildOptions.of(MINIMAL);
    byte[] encoded = encode(codec, source);
    byte[] wrongSchema = encoded.clone();
    int schemaAt = indexOf(encoded, HexFormat.of().parseHex(codec.formatId().split(":")[1]));
    assertThat(schemaAt).isAtLeast(1);
    byte[] oldVersion = encoded.clone();
    oldVersion[schemaAt - 1] = 1;
    assertThat(assertThrows(SerializationException.class, () -> decode(codec, oldVersion)))
        .hasMessageThat()
        .contains("version");
    wrongSchema[schemaAt] ^= 1;
    assertThrows(SerializationException.class, () -> decode(codec, wrongSchema));
    byte[] wrongChecksum = encoded.clone();
    int checksumAt = indexOf(encoded, source.checksum().getBytes(StandardCharsets.UTF_8));
    assertThat(checksumAt).isGreaterThan(schemaAt);
    wrongChecksum[checksumAt] = wrongChecksum[checksumAt] == '0' ? (byte) '1' : (byte) '0';
    assertThrows(SerializationException.class, () -> decode(codec, wrongChecksum));
    for (int cut : new int[] {0, 1, schemaAt + 31, checksumAt + 20, encoded.length - 1}) {
      byte[] truncated = Arrays.copyOf(encoded, cut);
      assertThrows(SerializationException.class, () -> decode(codec, truncated));
    }
    var bytes = new ByteArrayOutputStream();
    bytes.write(encoded, 0, schemaAt + 32);
    CodedOutputStream out = CodedOutputStream.newInstance(bytes);
    out.writeUInt32NoTag(Integer.MAX_VALUE); // Fragment count, before any fragment allocation.
    out.flush();
    var admission = LIMITS.newAdmission();
    assertThrows(
        SerializationException.class,
        () -> codecs(codec).deserializeMemoized(bytes.toByteArray(), admission));
    assertThat(admission.snapshot().objects()).isLessThan(5);
  }

  @Test
  public void tinyBudgetsStopBeforeAllocationsAndUnboundedEntryPointIsRejected() throws Exception {
    var codec = new NativeBuildOptionsCodec(MINIMAL, RUNTIME_ID);
    byte[] bytes = encode(codec, BuildOptions.of(MINIMAL));
    for (SerializationLimits limit :
        List.of(
            new SerializationLimits(1, 1, 1, 4096, 4096, 1 << 20),
            new SerializationLimits(10000, 1, 16, 1, 10000, 1 << 20),
            new SerializationLimits(10000, 1, 16, 4096, 4096, 16))) {
      var admission = limit.newAdmission();
      assertThrows(
          SerializationException.class, () -> codecs(codec).deserializeMemoized(bytes, admission));
      assertThat(admission.snapshot().allocationBytes()).isAtMost(limit.maxAllocationBytes());
      assertThat(admission.snapshot().objects()).isAtMost(limit.maxObjects());
    }
    assertThrows(SerializationException.class, () -> codecs(codec).deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () ->
            codecs(codec)
                .serializeMemoizedToStream(
                    BuildOptions.of(MINIMAL), new ByteArrayOutputStream(), 256));
  }

  private record Forgotten(byte[] bytes, WeakReference<BuildOptions> original, String checksum) {}

  private static Forgotten encodeAndForget(NativeBuildOptionsCodec codec) throws Exception {
    BuildOptions source =
        BuildOptions.of(MINIMAL).toBuilder()
            .addStarlarkOption(label("//flags:bool"), true)
            .addStarlarkOption(
                label("//flags:int"),
                StarlarkInt.of(new BigInteger("123456789012345678901234567890")))
            .addStarlarkOption(label("//flags:java_int"), 12)
            .addStarlarkOption(label("//flags:label"), label("@@repo+module//pkg:target"))
            .addStarlarkOption(label("//flags:list"), ImmutableList.of("a", "b"))
            .addStarlarkOption(label("//flags:starlark_list"), StarlarkList.immutableOf("a", "b"))
            .addStarlarkOption(label("//flags:tuple"), Tuple.of("a", "b"))
            .addStarlarkOption(
                label("//flags:text"), StringEncoding.unicodeToInternal("non-default-雪-😀"))
            .build();
    return new Forgotten(encode(codec, source), new WeakReference<>(source), source.checksum());
  }

  private static void assertAllFields(BuildOptions expected, BuildOptions actual) {
    assertThat(actual.checksum()).isEqualTo(expected.checksum());
    assertThat(actual.getFragmentClasses())
        .containsExactlyElementsIn(expected.getFragmentClasses());
    for (var type : expected.getFragmentClasses()) {
      assertThat(actual.get(type)).isNotSameInstanceAs(expected.get(type));
      for (var definition : OptionDefinition.getOptionDefinitions(type)) {
        Object actualValue = definition.getValue(actual.get(type));
        Object expectedValue = definition.getValue(expected.get(type));
        if (expectedValue instanceof TestShardingStrategy expectedStrategy) {
          assertThat(actualValue).isInstanceOf(TestShardingStrategy.class);
          assertThat(actualValue.getClass()).isEqualTo(expectedValue.getClass());
          assertThat(TestShardingStrategy.serializationCode((TestShardingStrategy) actualValue))
              .isEqualTo(TestShardingStrategy.serializationCode(expectedStrategy));
        } else {
          assertThat(actualValue).isEqualTo(expectedValue);
        }
      }
    }
    assertThat(actual.getStarlarkOptions()).isEqualTo(expected.getStarlarkOptions());
  }

  private static void set(FragmentOptions options, String name, Object value) {
    OptionDefinition.getOptionDefinitions(options.getOptionsClass()).stream()
        .filter(definition -> definition.getOptionName().equals(name))
        .findFirst()
        .orElseThrow()
        .setValue(options, value);
  }

  private static Label label(String text) {
    return Label.parseCanonicalUnchecked(text);
  }

  private static ObjectCodecs codecs(NativeBuildOptionsCodec codec) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    codec.registerWith(registry);
    return new ObjectCodecs(registry.build());
  }

  private static byte[] encode(NativeBuildOptionsCodec codec, BuildOptions value) throws Exception {
    var output = new ByteArrayOutputStream();
    codecs(codec).serializeMemoizedToStream(value, output, 256, LIMITS.newAdmission());
    return output.toByteArray();
  }

  private static BuildOptions decode(NativeBuildOptionsCodec codec, byte[] bytes) throws Exception {
    return (BuildOptions) codecs(codec).deserializeMemoized(bytes, LIMITS.newAdmission());
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    for (int at = 0; at <= haystack.length - needle.length; at++) {
      if (Arrays.equals(haystack, at, at + needle.length, needle, 0, needle.length)) {
        return at;
      }
    }
    return -1;
  }
}
