// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.ShellConfiguration;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.skyframe.config.PlatformMappingKey;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.common.options.Converters;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Per-operation ownership, failure cleanup and observable scalar/key occurrence boundaries. */
@RunWith(JUnit4.class)
public final class RawOptionValueStateTest {
  @OptionsClass
  public abstract static class BoxOptions extends FragmentOptions {
    @Option(
        name = "snapshot_boolean",
        defaultValue = "false",
        converter = Converters.BooleanConverter.class,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Fixture.")
    public abstract Boolean getBooleanValue();

    @Option(
        name = "snapshot_integer",
        defaultValue = "0",
        converter = Converters.IntegerConverter.class,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Fixture.")
    public abstract Integer getIntegerValue();

    @Option(
        name = "snapshot_long",
        defaultValue = "0",
        converter = Converters.LongConverter.class,
        documentationCategory = OptionDocumentationCategory.UNDOCUMENTED,
        effectTags = {OptionEffectTag.NO_OP},
        metadataTags = {OptionMetadataTag.HIDDEN},
        help = "Fixture.")
    public abstract Long getLongValue();
  }

  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 200000, 16L << 20);
  private static final ImmutableList<Class<? extends FragmentOptions>> CLASSES =
      ImmutableList.of(BoxOptions.class, PlatformOptions.class, ShellConfiguration.Options.class);
  private final NativeBuildOptionsCodec options =
      NativeBuildOptionsCodec.forSnapshots(CLASSES, "d".repeat(64));
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private ObjectCodecRegistry registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(registry, options);
    registry.add(new FixtureCodec());
    return registry.build();
  }

  private NativeAnalysisObjectCodecs.Operation operation() throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry(), fileSystem, LIMITS, true);
  }

  private byte[] encode(Object value) throws SerializationException {
    var operation = operation();
    var out = new ByteArrayOutputStream();
    operation.serializeMemoizedToStream(value, out, 256);
    assertThat(operation.retainedRawOptionValues()).isEqualTo(0);
    return out.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    var operation = operation();
    Object value = operation.deserializeMemoized(bytes);
    assertThat(operation.retainedRawOptionValues()).isEqualTo(0);
    return value;
  }

  private record Fixture(Object first, Object second) {}

  private final class FixtureCodec implements ObjectCodec<Fixture> {
    @Override
    public Class<Fixture> getEncodedClass() {
      return Fixture.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, Fixture value, CodedOutputStream out)
        throws SerializationException, IOException {
      options.writeSnapshotStarlark(c, value.first(), out);
      options.writeSnapshotStarlark(c, value.second(), out);
    }

    @Override
    public Fixture deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      return new Fixture(options.readSnapshotStarlark(c, in), options.readSnapshotStarlark(c, in));
    }
  }

  @Test
  public void stateUsesReferenceIdentityAndRefusesCyclesAndShapeChanges() throws Exception {
    var admission = LIMITS.newAdmission();
    var state = new RawOptionValueState(admission);
    state.bind(admission, options);
    var first = new ArrayList<>(List.of("same"));
    var equal = new ArrayList<>(first);
    var holder = state.value(first, 0);
    assertThat(state.value(first, 0)).isSameInstanceAs(holder);
    assertThat(state.value(equal, 0)).isNotSameInstanceAs(holder);
    assertThrows(SerializationException.class, () -> state.value(first, 1));
    holder.writing = true;
    assertThrows(SerializationException.class, () -> state.value(first, 0));
    holder.writing = false;
    state.clear();
    assertThat(state.size()).isEqualTo(0);
    assertThrows(SerializationException.class, () -> state.value(first, 0));
  }

  @Test
  public void bucketAndHolderAllocationsAreAdmittedBeforeInsertion() throws Exception {
    var limits = new SerializationLimits(1, 100, 32, 16, 100, 1024);
    var admission = limits.newAdmission();
    var state = new RawOptionValueState(admission);
    state.bind(admission, options);
    assertThrows(SerializationException.class, () -> state.value(new Object(), 0));
    assertThat(state.size()).isEqualTo(0);
    assertThat(admission.snapshot().objects()).isAtMost(limits.maxObjects());
    state.clear();
  }

  @Test
  public void foreignAdmissionSchemaAndHolderCannotCrossOperationBoundary() throws Exception {
    var sourceAdmission = LIMITS.newAdmission();
    var source = new RawOptionValueState(sourceAdmission);
    source.bind(sourceAdmission, options);
    assertThrows(SerializationException.class, () -> source.bind(LIMITS.newAdmission(), options));
    assertThrows(
        SerializationException.class,
        () ->
            source.bind(
                sourceAdmission, NativeBuildOptionsCodec.forSnapshots(CLASSES, "d".repeat(64))));
    var foreignDependency =
        new ObjectCodecs(
            registry(), ImmutableClassToInstanceMap.of(RawOptionValueState.class, source));
    assertThat(
            assertThrows(
                SerializationException.class,
                () ->
                    foreignDependency.serializeMemoizedToStream(
                        new Fixture(false, false),
                        new ByteArrayOutputStream(),
                        256,
                        LIMITS.newAdmission())))
        .hasMessageThat()
        .contains("different operation/schema");
    var holder = source.value(Boolean.FALSE, 0);
    var destinationAdmission = LIMITS.newAdmission();
    var destination = new RawOptionValueState(destinationAdmission);
    var local =
        new ObjectCodecs(
            registry(), ImmutableClassToInstanceMap.of(RawOptionValueState.class, destination));
    assertThat(
            assertThrows(
                SerializationException.class,
                () ->
                    local.serializeMemoizedToStream(
                        holder, new ByteArrayOutputStream(), 256, destinationAdmission)))
        .hasMessageThat()
        .contains("different operation");
    source.clear();
    destination.clear();
  }

  private record Forgotten(
      NativeAnalysisObjectCodecs.Operation operation, WeakReference<Object> source, byte[] bytes) {}

  private Forgotten completeAndForget(boolean fail) throws Exception {
    Object list = new ArrayList<>(List.of("one", "two"));
    var fixture = new Fixture(list, fail ? new Object() : list);
    var operation = operation();
    var out = new ByteArrayOutputStream();
    if (fail) {
      assertThrows(
          SerializationException.class,
          () -> operation.serializeMemoizedToStream(fixture, out, 256));
    } else {
      operation.serializeMemoizedToStream(fixture, out, 256);
    }
    assertThat(operation.retainedRawOptionValues()).isEqualTo(0);
    return new Forgotten(operation, new WeakReference<>(list), out.toByteArray());
  }

  @Test
  public void successAndFailureReleaseRawTableWhileOperationRemainsLive() throws Exception {
    for (boolean fail : new boolean[] {false, true}) {
      var result = completeAndForget(fail);
      GcFinalization.awaitClear(result.source());
      assertThat(result.operation().retainedRawOptionValues()).isEqualTo(0);
      assertThrows(
          SerializationException.class,
          () -> result.operation().deserializeMemoized(result.bytes()));
      if (!fail) {
        var restored = (Fixture) decode(result.bytes());
        assertThat(restored.first()).isSameInstanceAs(restored.second());
        assertThat(restored.first()).isInstanceOf(ArrayList.class);
      }
    }
  }

  private static void set(FragmentOptions options, String name, Object value) {
    OptionDefinition.getOptionDefinitions(options.getOptionsClass()).stream()
        .filter(field -> field.getOptionName().equals(name))
        .findFirst()
        .orElseThrow()
        .setValue(options, value);
  }

  @Test
  public void nativeSingletonAndEmptyListsRetainOccurrencesAndImmutableBehavior() throws Exception {
    var singleton = Collections.singletonList(new String("native"));
    var distinct = Collections.singletonList(singleton.getFirst());
    var page =
        new Object[] {
          new Fixture(singleton, singleton), new Fixture(distinct, Collections.emptyList())
        };
    var restored = (Object[]) decode(encode(page));
    var first = (Fixture) restored[0];
    var second = (Fixture) restored[1];
    assertThat(first.first()).isSameInstanceAs(first.second());
    assertThat(first.first()).isEqualTo(second.first());
    assertThat(first.first()).isNotSameInstanceAs(second.first());
    assertThat(first.first().getClass()).isSameInstanceAs(singleton.getClass());
    assertThat(second.second()).isSameInstanceAs(Collections.emptyList());
    @SuppressWarnings("unchecked")
    var list = (List<String>) first.first();
    assertThat(list.getFirst()).isSameInstanceAs(((List<?>) second.first()).getFirst());
    assertThrows(UnsupportedOperationException.class, () -> list.add("more"));
    assertThrows(UnsupportedOperationException.class, () -> list.set(0, "changed"));
  }

  @SuppressWarnings({"removal", "BoxedPrimitiveConstructor"})
  private static Object[] freshBoxes() {
    return new Object[] {new Boolean(false), new Integer(7), new Long(9)};
  }

  private static BuildOptions boxedOptions(Object[] values) throws Exception {
    var options = BuildOptions.of(ImmutableList.of(BoxOptions.class));
    var boxes = options.get(BoxOptions.class);
    set(boxes, "snapshot_boolean", values[0]);
    set(boxes, "snapshot_integer", values[1]);
    set(boxes, "snapshot_long", values[2]);
    return options;
  }

  @Test
  public void boxedSharedDistinctAndCanonicalCachedOccurrencesStayDifferent() throws Exception {
    Object[] shared = freshBoxes();
    Object[] page = {
      boxedOptions(shared),
      boxedOptions(shared),
      boxedOptions(freshBoxes()),
      boxedOptions(new Object[] {Boolean.FALSE, Integer.valueOf(7), Long.valueOf(9)})
    };
    Object[] restored = (Object[]) decode(encode(page));
    var first = ((BuildOptions) restored[0]).get(BoxOptions.class);
    var same = ((BuildOptions) restored[1]).get(BoxOptions.class);
    var equal = ((BuildOptions) restored[2]).get(BoxOptions.class);
    var canonical = ((BuildOptions) restored[3]).get(BoxOptions.class);
    for (var field : OptionDefinition.getOptionDefinitions(BoxOptions.class)) {
      assertThat(field.getValue(first)).isSameInstanceAs(field.getValue(same));
      assertThat(field.getValue(first)).isEqualTo(field.getValue(equal));
      assertThat(field.getValue(first)).isNotSameInstanceAs(field.getValue(equal));
      assertThat(field.getValue(first)).isNotSameInstanceAs(field.getValue(canonical));
    }
    assertThat(canonical.getBooleanValue()).isSameInstanceAs(Boolean.FALSE);
    assertThat(canonical.getIntegerValue()).isSameInstanceAs(Integer.valueOf(7));
    assertThat(canonical.getLongValue()).isSameInstanceAs(Long.valueOf(9));
  }

  private static Object[] mappingPage(String path) throws Exception {
    BuildOptions options =
        BuildOptions.of(
            CLASSES, path.isEmpty() ? "--platform_mappings=" : "--platform_mappings=" + path);
    var mapping = options.get(PlatformOptions.class).getPlatformMappingKey();
    set(
        options.get(ShellConfiguration.Options.class),
        "shell_executable",
        mapping.getWorkspaceRelativeMappingPath());
    return new Object[] {options, mapping.getWorkspaceRelativeMappingPath()};
  }

  private static void assertMappingAlias(Object[] restored) {
    var options = (BuildOptions) restored[0];
    assertThat(
            options
                .get(PlatformOptions.class)
                .getPlatformMappingKey()
                .getWorkspaceRelativeMappingPath())
        .isSameInstanceAs(restored[1]);
    assertThat(options.get(ShellConfiguration.Options.class).getShellExecutable())
        .isSameInstanceAs(restored[1]);
  }

  @Test
  public void defaultMappingPathUsesItsExactNativeConstant() throws Exception {
    Object[] restored = (Object[]) decode(encode(mappingPage("")));
    assertMappingAlias(restored);
    assertThat(((BuildOptions) restored[0]).get(PlatformOptions.class).getPlatformMappingKey())
        .isSameInstanceAs(PlatformMappingKey.DEFAULT);
  }

  @Test
  public void warmExplicitMappingInternerSubstitutionFailsClosed() throws Exception {
    Object[] page = mappingPage("mapping-warm-raw-options-test");
    var key = ((BuildOptions) page[0]).get(PlatformOptions.class).getPlatformMappingKey();
    byte[] bytes = encode(page);
    assertThat(assertThrows(SerializationException.class, () -> decode(bytes)))
        .hasMessageThat()
        .contains("interner replaced");
    assertThat(key.getWorkspaceRelativeMappingPath()).isSameInstanceAs(page[1]);
  }

  private record ColdMapping(byte[] bytes, WeakReference<PlatformMappingKey> key) {}

  private ColdMapping forgetMapping() throws Exception {
    Object[] page = mappingPage("mapping-cold-raw-options-test");
    var key = ((BuildOptions) page[0]).get(PlatformOptions.class).getPlatformMappingKey();
    return new ColdMapping(encode(page), new WeakReference<>(key));
  }

  @Test
  public void coldExplicitMappingRestoresItsSharedPathAfterOriginalKeyCollects() throws Exception {
    var forgotten = forgetMapping();
    GcFinalization.awaitClear(forgotten.key());
    assertMappingAlias((Object[]) decode(forgotten.bytes()));
  }
}
