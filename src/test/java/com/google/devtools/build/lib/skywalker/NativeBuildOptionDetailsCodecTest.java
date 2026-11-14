// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptionDetails;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.java.JavaOptions;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.common.options.OptionDefinition;
import com.google.devtools.common.options.OptionMetadataTag;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.starlark.java.eval.StarlarkInt;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Actual recorded metadata plus finite raw-value sharing, with no current-options reconstruction.
 */
@RunWith(JUnit4.class)
public final class NativeBuildOptionDetailsCodecTest extends BuildViewTestCase {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(500000, 100000, 128, 65536, 1000000, 64L << 20);

  private ObjectCodecRegistry.Builder registry() {
    var result = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    var options =
        NativeBuildOptionsCodec.forSnapshots(
            ruleClassProvider.getFragmentRegistry().getOptionsClasses(), "9".repeat(64));
    NativeAnalysisObjectCodecs.addTo(result, options);
    result.add(new NativeBuildOptionDetailsCodec(options));
    return result;
  }

  private byte[] encode(Object value) throws SerializationException {
    return encode(registry(), value);
  }

  private byte[] encode(ObjectCodecRegistry.Builder registry, Object value)
      throws SerializationException {
    var out = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS, true)
        .serializeMemoizedToStream(value, out, 256);
    return out.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS, true)
        .deserializeMemoized(bytes);
  }

  private static boolean internal(OptionDefinition definition) {
    return Arrays.asList(definition.getOptionMetadataTags()).contains(OptionMetadataTag.INTERNAL);
  }

  private record Entry(
      String name, Class<? extends FragmentOptions> type, Object value, boolean multiple) {}

  private static ArrayList<Entry> entries(BuildOptions options, Map<String, Object> replacements) {
    var entries = new ArrayList<Entry>();
    for (var fragment : options.getNativeOptions()) {
      for (var field : OptionDefinition.getOptionDefinitions(fragment.getOptionsClass())) {
        if (!internal(field)) {
          entries.add(
              new Entry(
                  field.getOptionName(),
                  fragment.getOptionsClass(),
                  replacements.containsKey(field.getOptionName())
                      ? replacements.get(field.getOptionName())
                      : field.getValue(fragment),
                  field.allowsMultiple()));
        }
      }
    }
    return entries;
  }

  private static ImmutableMap<String, String> oldNames(BuildOptions options) {
    var names = ImmutableMap.<String, String>builder();
    for (var fragment : options.getNativeOptions()) {
      for (var field : OptionDefinition.getOptionDefinitions(fragment.getOptionsClass())) {
        if (!internal(field) && !field.getOldOptionName().isEmpty()) {
          names.put(field.getOldOptionName(), field.getOptionName());
        }
      }
    }
    return names.buildOrThrow();
  }

  private static BuildOptionDetails build(
      List<Entry> entries,
      ImmutableMap<String, String> names,
      ImmutableMap<Label, Object> starlark) {
    var builder = BuildOptionDetails.serializationBuilder(entries.size());
    for (var entry : entries) {
      builder.add(entry.name(), entry.type(), entry.value(), entry.multiple());
    }
    return builder.build(names, starlark);
  }

  private static BuildOptionDetails snapshot(
      BuildOptions options,
      Map<String, Object> replacements,
      ImmutableMap<Label, Object> starlark) {
    return build(entries(options, replacements), oldNames(options), starlark);
  }

  private static void assertMetadata(BuildOptionDetails source, BuildOptionDetails restored) {
    assertThat(restored).isNotSameInstanceAs(source);
    assertThat(restored.nativeOptionNamesForSerialization())
        .containsExactlyElementsIn(source.nativeOptionNamesForSerialization())
        .inOrder();
    for (String name : source.nativeOptionNamesForSerialization()) {
      assertThat(restored.getOptionClass(name)).isSameInstanceAs(source.getOptionClass(name));
      assertThat(restored.getOptionValue(name)).isEqualTo(source.getOptionValue(name));
      assertThat(restored.allowsMultipleValues(name)).isEqualTo(source.allowsMultipleValues(name));
      assertThat(restored.isNonConfigurable(name)).isEqualTo(source.isNonConfigurable(name));
    }
    assertThat(restored.oldNamesForSerialization()).isEqualTo(source.oldNamesForSerialization());
    for (var alias : source.oldNamesForSerialization().entrySet()) {
      assertThat(restored.getCanonicalName(alias.getKey())).isEqualTo(alias.getValue());
    }
    assertThat(restored.getCanonicalName("not-an-option")).isEqualTo("not-an-option");
    assertThat(restored.getOptionClass("not-an-option")).isNull();
    assertThat(restored.allowsMultipleValues("not-an-option")).isFalse();
    assertThat(restored.starlarkOptionsForSerialization())
        .isEqualTo(source.starlarkOptionsForSerialization());
  }

  @Test
  public void actualNativeRecordedValuesSurviveLaterCurrentFieldReplacement() throws Exception {
    useConfiguration("--jvmopt=-Xmx64m", "--define=mode=recorded", "--test_arg=recorded");
    var original = getTargetConfiguration().getBuildOptionDetails();
    var current = getTargetConfiguration().getOptions().clone();
    OptionDefinition.getOptionDefinitions(JavaOptions.class).stream()
        .filter(o -> o.getOptionName().equals("jvmopt"))
        .findFirst()
        .orElseThrow()
        .setValue(current.get(JavaOptions.class), new ArrayList<>(List.of("-Xmx256m")));
    var decoded = (Object[]) decode(encode(new Object[] {original, current, original}));
    var snapshot = (BuildOptionDetails) decoded[0];
    assertMetadata(original, snapshot);
    assertThat(snapshot).isSameInstanceAs(decoded[2]);
    assertThat(snapshot.getOptionValue("jvmopt"))
        .isNotEqualTo(((BuildOptions) decoded[1]).get(JavaOptions.class).getJvmOpts());
    assertThat(snapshot.allowsMultipleValues("jvmopt")).isTrue();
    assertThat(snapshot.allowsMultipleValues("java_header_compilation")).isFalse();
    assertThat(snapshot.getCanonicalName("experimental_java_header_compilation"))
        .isEqualTo("java_header_compilation");
    for (var options : getTargetConfiguration().getOptions().getNativeOptions()) {
      for (var field : OptionDefinition.getOptionDefinitions(options.getOptionsClass())) {
        if (internal(field)) {
          assertThat(snapshot.getOptionClass(field.getOptionName())).isNull();
        }
      }
    }
  }

  @Test
  public void rawMutableSharedAndEqualDistinctListsKeepAliasesAndMutability() throws Exception {
    var options = BuildOptions.of(ImmutableList.of(JavaOptions.class));
    var shared = new ArrayList<>(List.of("-Xmx64m", "-Xms16m"));
    var separate = new ArrayList<>(shared);
    var first =
        snapshot(options, Map.of("jvmopt", shared, "host_jvmopt", shared), ImmutableMap.of());
    var equal =
        snapshot(options, Map.of("jvmopt", separate, "host_jvmopt", shared), ImmutableMap.of());
    var page = (Object[]) decode(encode(new Object[] {first, equal}));
    var a = (BuildOptionDetails) page[0];
    var b = (BuildOptionDetails) page[1];
    assertMetadata(first, a);
    assertMetadata(equal, b);
    assertThat(a.getOptionValue("jvmopt")).isSameInstanceAs(a.getOptionValue("host_jvmopt"));
    assertThat(a.getOptionValue("jvmopt")).isSameInstanceAs(b.getOptionValue("host_jvmopt"));
    assertThat(a.getOptionValue("jvmopt")).isEqualTo(b.getOptionValue("jvmopt"));
    assertThat(a.getOptionValue("jvmopt")).isNotSameInstanceAs(b.getOptionValue("jvmopt"));
    @SuppressWarnings("unchecked")
    var list = (List<String>) a.getOptionValue("jvmopt");
    assertThat(list.getClass()).isSameInstanceAs(ArrayList.class);
    list.add("-ea");
    assertThat((List<?>) b.getOptionValue("host_jvmopt")).contains("-ea");
    assertThat((List<?>) b.getOptionValue("jvmopt")).doesNotContain("-ea");
  }

  @Test
  public void finiteListRepresentationsKeepMutableFixedAndImmutableBehavior() throws Exception {
    var options = BuildOptions.of(ImmutableList.of(JavaOptions.class));
    List<List<String>> originals =
        List.of(
            new ArrayList<>(List.of("a", "b")),
            Arrays.asList("a", "b"),
            List.of("a", "b"),
            ImmutableList.of("a", "b"));
    for (List<String> original : originals) {
      var source = snapshot(options, Map.of("jvmopt", original), ImmutableMap.of());
      var copy = (BuildOptionDetails) decode(encode(source));
      @SuppressWarnings("unchecked")
      var restored = (List<String>) copy.getOptionValue("jvmopt");
      assertThat(restored).containsExactly("a", "b").inOrder();
      if (original instanceof ArrayList) {
        restored.add("c");
      } else {
        assertThrows(UnsupportedOperationException.class, () -> restored.add("c"));
      }
      if (original instanceof ArrayList || original.getClass() == Arrays.asList("x").getClass()) {
        restored.set(0, "changed");
        assertThat(restored.get(0)).isEqualTo("changed");
      } else {
        assertThrows(UnsupportedOperationException.class, () -> restored.set(0, "changed"));
      }
    }
  }

  @Test
  public void rawMapAliasesKeepInsertionOrderAndMutableVersusReadOnlyWrappers() throws Exception {
    var options = BuildOptions.of(ImmutableList.of(JavaOptions.class));
    var map = new LinkedHashMap<String, Label>();
    map.put("Second", Label.parseCanonicalUnchecked("//tools:second"));
    map.put("First", Label.parseCanonicalUnchecked("//tools:first"));
    var separate = new LinkedHashMap<>(map);
    var first = snapshot(options, Map.of("bytecode_optimizers", map), ImmutableMap.of());
    var second = snapshot(options, Map.of("bytecode_optimizers", map), ImmutableMap.of());
    var third = snapshot(options, Map.of("bytecode_optimizers", separate), ImmutableMap.of());
    var readOnlyWrapper = Collections.unmodifiableMap(new LinkedHashMap<>(map));
    var separateReadOnlyWrapper = Collections.unmodifiableMap(new LinkedHashMap<>(map));
    var readOnly =
        snapshot(options, Map.of("bytecode_optimizers", readOnlyWrapper), ImmutableMap.of());
    var sharedReadOnly =
        snapshot(options, Map.of("bytecode_optimizers", readOnlyWrapper), ImmutableMap.of());
    var separateReadOnly =
        snapshot(
            options, Map.of("bytecode_optimizers", separateReadOnlyWrapper), ImmutableMap.of());
    var page =
        (Object[])
            decode(
                encode(
                    new Object[] {
                      first, second, third, readOnly, sharedReadOnly, separateReadOnly
                    }));
    @SuppressWarnings("unchecked")
    var a =
        (Map<String, Label>) ((BuildOptionDetails) page[0]).getOptionValue("bytecode_optimizers");
    assertThat(a)
        .isSameInstanceAs(((BuildOptionDetails) page[1]).getOptionValue("bytecode_optimizers"));
    assertThat(a).isEqualTo(((BuildOptionDetails) page[2]).getOptionValue("bytecode_optimizers"));
    assertThat(a)
        .isNotSameInstanceAs(((BuildOptionDetails) page[2]).getOptionValue("bytecode_optimizers"));
    assertThat(a.keySet()).containsExactly("Second", "First").inOrder();
    a.put("New", Label.parseCanonicalUnchecked("//tools:new"));
    @SuppressWarnings("unchecked")
    var frozen =
        (Map<String, Label>) ((BuildOptionDetails) page[3]).getOptionValue("bytecode_optimizers");
    assertThat(frozen.keySet()).containsExactly("Second", "First").inOrder();
    assertThat(frozen)
        .isSameInstanceAs(((BuildOptionDetails) page[4]).getOptionValue("bytecode_optimizers"));
    assertThat(frozen)
        .isEqualTo(((BuildOptionDetails) page[5]).getOptionValue("bytecode_optimizers"));
    assertThat(frozen)
        .isNotSameInstanceAs(((BuildOptionDetails) page[5]).getOptionValue("bytecode_optimizers"));
    @SuppressWarnings("unchecked")
    var separateFrozen =
        (Map<String, Label>) ((BuildOptionDetails) page[5]).getOptionValue("bytecode_optimizers");
    assertThrows(
        UnsupportedOperationException.class,
        () -> separateFrozen.put("New", Label.parseCanonicalUnchecked("//tools:new")));
    assertThrows(
        UnsupportedOperationException.class,
        () -> frozen.put("New", Label.parseCanonicalUnchecked("//tools:new")));
  }

  @Test
  public void entryOccurrencesPreserveSharedMutableAndImmutableNativeVariants() throws Exception {
    var options = BuildOptions.of(ImmutableList.of(CoreOptions.class));
    var shared = new AbstractMap.SimpleEntry<>("shared", "old");
    var separate = new AbstractMap.SimpleEntry<>("shared", "old");
    var immutable = new AbstractMap.SimpleImmutableEntry<>("immutable", "old");
    var guava = Maps.immutableEntry("guava", "old");
    var entries =
        new ArrayList<Map.Entry<String, String>>(
            List.of(shared, shared, separate, immutable, guava));
    var source = snapshot(options, Map.of("define", entries), ImmutableMap.of());
    var decoded = (BuildOptionDetails) decode(encode(source));
    @SuppressWarnings("unchecked")
    var restored = (List<Map.Entry<String, String>>) decoded.getOptionValue("define");
    assertThat(restored.get(0)).isSameInstanceAs(restored.get(1));
    assertThat(restored.get(0)).isEqualTo(restored.get(2));
    assertThat(restored.get(0)).isNotSameInstanceAs(restored.get(2));
    restored.get(0).setValue("changed");
    assertThat(restored.get(1).getValue()).isEqualTo("changed");
    assertThat(restored.get(2).getValue()).isEqualTo("old");
    assertThrows(UnsupportedOperationException.class, () -> restored.get(3).setValue("changed"));
    assertThrows(UnsupportedOperationException.class, () -> restored.get(4).setValue("changed"));
  }

  @Test
  public void starlarkFiveTypesAndOuterMapShareCurrentAndRecordedOccurrences() throws Exception {
    String text = "shared text";
    ImmutableMap<Label, Object> values =
        ImmutableMap.of(
            Label.parseCanonicalUnchecked("//flags:a"),
            true,
            Label.parseCanonicalUnchecked("//flags:b"),
            StarlarkInt.of(987654321),
            Label.parseCanonicalUnchecked("//flags:c"),
            ImmutableList.of(text),
            Label.parseCanonicalUnchecked("//flags:d"),
            ImmutableSet.of(text),
            Label.parseCanonicalUnchecked("//flags:e"),
            text);
    var base = BuildOptions.of(ImmutableList.of(CoreOptions.class));
    var current =
        BuildOptions.builder().merge(base).buildWithStarlarkOptionsForSerialization(values);
    var source = snapshot(base, Map.of(), values);
    for (boolean optionsFirst : new boolean[] {false, true}) {
      var page =
          (Object[])
              decode(
                  encode(
                      new Object[] {
                        optionsFirst ? current : source,
                        optionsFirst ? source : current,
                        values,
                        text
                      }));
      var details = (BuildOptionDetails) page[optionsFirst ? 1 : 0];
      var options = (BuildOptions) page[optionsFirst ? 0 : 1];
      assertThat(details.starlarkOptionsForSerialization()).isSameInstanceAs(page[2]);
      assertThat(options.getStarlarkOptions()).isSameInstanceAs(page[2]);
      assertThat(details.getOptionValue(Label.parseCanonicalUnchecked("//flags:e")))
          .isSameInstanceAs(page[3]);
      assertThat(
              ((List<?>) details.getOptionValue(Label.parseCanonicalUnchecked("//flags:c"))).get(0))
          .isSameInstanceAs(page[3]);
      assertThat(
              ((ImmutableSet<?>) details.getOptionValue(Label.parseCanonicalUnchecked("//flags:d")))
                  .iterator()
                  .next())
          .isSameInstanceAs(page[3]);
      assertMetadata(source, details);
    }
  }

  private record Forgotten(
      byte[] bytes, WeakReference<BuildOptionDetails> details, WeakReference<Object> list) {}

  private Forgotten forget() throws Exception {
    var options = BuildOptions.of(ImmutableList.of(JavaOptions.class));
    var list = new ArrayList<>(List.of("captured"));
    var source = snapshot(options, Map.of("jvmopt", list, "host_jvmopt", list), ImmutableMap.of());
    return new Forgotten(encode(source), new WeakReference<>(source), new WeakReference<>(list));
  }

  @Test
  public void originalsCollectBeforeRepeatedFreshReadersRestorePrivateSnapshots() throws Exception {
    var old = forget();
    GcFinalization.awaitClear(old.details());
    GcFinalization.awaitClear(old.list());
    for (int i = 0; i < 3; i++) {
      var restored = (BuildOptionDetails) decode(old.bytes());
      assertThat(restored.getOptionValue("jvmopt"))
          .isSameInstanceAs(restored.getOptionValue("host_jvmopt"));
      assertThat((List<?>) restored.getOptionValue("jvmopt")).containsExactly("captured");
    }
  }

  @Test
  public void unknownIncompleteInternalOutOfOrderAndWrongMultiplicitySnapshotsFail()
      throws Exception {
    var options = BuildOptions.of(ImmutableList.of(CoreOptions.class));
    var entries = entries(options, Map.of());
    var names = oldNames(options);
    var unknown = new ArrayList<>(entries);
    var first = unknown.get(0);
    unknown.set(0, new Entry("unknown_option", first.type(), first.value(), first.multiple()));
    assertThrows(
        SerializationException.class, () -> encode(build(unknown, names, ImmutableMap.of())));
    var incomplete = new ArrayList<>(entries);
    incomplete.remove(incomplete.size() - 1);
    assertThrows(
        SerializationException.class, () -> encode(build(incomplete, names, ImmutableMap.of())));
    var wrongMultiple = new ArrayList<>(entries);
    wrongMultiple.set(0, new Entry(first.name(), first.type(), first.value(), !first.multiple()));
    assertThrows(
        SerializationException.class, () -> encode(build(wrongMultiple, names, ImmutableMap.of())));
    var reversed = new ArrayList<>(entries);
    Collections.reverse(reversed);
    assertThrows(
        SerializationException.class, () -> encode(build(reversed, names, ImmutableMap.of())));
    assertThrows(
        SerializationException.class,
        () -> encode(build(entries, ImmutableMap.of("forged", "cpu"), ImmutableMap.of())));
    var internal =
        OptionDefinition.getOptionDefinitions(CoreOptions.class).stream()
            .filter(NativeBuildOptionDetailsCodecTest::internal)
            .findFirst()
            .orElseThrow();
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                build(
                    List.of(
                        new Entry(
                            internal.getOptionName(),
                            CoreOptions.class,
                            internal.getValue(options.get(CoreOptions.class)),
                            internal.allowsMultiple())),
                    ImmutableMap.of(),
                    ImmutableMap.of())));
    assertThrows(
        SerializationException.class,
        () ->
            encode(
                snapshot(
                    options,
                    Map.of("cpu", Label.parseCanonicalUnchecked("//wrong:type")),
                    ImmutableMap.of())));
  }

  @Test
  public void malformedWireMissingResourceAndAllStructuralLimitsReject() throws Exception {
    var source = getTargetConfiguration().getBuildOptionDetails();
    byte[] bytes = encode(source);
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      assertThrows(SerializationException.class, () -> decode(Arrays.copyOf(bytes, length)));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length + 1)));
    var wrong =
        registry()
            .add(
                new ObjectCodec<BuildOptionDetails>() {
                  @Override
                  public Class<BuildOptionDetails> getEncodedClass() {
                    return BuildOptionDetails.class;
                  }

                  @Override
                  public boolean autoRegister() {
                    return false;
                  }

                  @Override
                  public void serialize(
                      SerializationContext c, BuildOptionDetails v, CodedOutputStream out)
                      throws IOException {
                    out.writeUInt32NoTag(Integer.MAX_VALUE);
                  }

                  @Override
                  public BuildOptionDetails deserialize(
                      DeserializationContext c, CodedInputStream in) {
                    throw new AssertionError("writer only");
                  }
                });
    assertThrows(SerializationException.class, () -> decode(encode(wrong, source)));
    assertThrows(
        SerializationException.class,
        () ->
            NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS)
                .deserializeMemoized(bytes));
    assertThrows(
        SerializationException.class,
        () -> new ObjectCodecs(registry().build()).deserializeMemoized(bytes));
    for (var limits :
        List.of(
            new SerializationLimits(3, 100000, 128, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 2, 128, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 2, 65536, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 128, 1, 1000000, 64L << 20),
            new SerializationLimits(500000, 100000, 128, 65536, 1000000, 128))) {
      var operation =
          NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, limits, true);
      assertThrows(SerializationException.class, () -> operation.deserializeMemoized(bytes));
      assertThat(operation.snapshot().allocationBytes()).isAtMost(limits.maxAllocationBytes());
    }
  }
}
