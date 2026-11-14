// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.rules.java.JavaOptions;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.common.options.OptionDefinition;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** The native plugin snapshot shares only an actually immutable options list. */
@RunWith(JUnit4.class)
public final class NativeJavaOptionsCollectionsCodecTest {
  private static final String RUNTIME = "e".repeat(64);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 64, 65536, 100000, 16L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private static NativeBuildOptionsCodec optionsCodec(
      boolean shared, int maxText, int maxElements) {
    return new NativeBuildOptionsCodec(
        ImmutableList.of(JavaOptions.class), RUNTIME, maxText, maxElements, shared);
  }

  private static ObjectCodecRegistry registry(
      boolean shared, int maxText, int maxElements, boolean corruptLabels) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(registry, optionsCodec(shared, maxText, maxElements));
    if (corruptLabels) {
      // Produce a valid immutable string list in place of a valid source label list. When the
      // list precedes the options in the page, the bad field is a memo backreference.
      registry.add(
          NativeAnalysisObjectCodecs.typed(
              ImmutableList.class,
              (c, value, out) -> {
                out.writeUInt32NoTag(value.size());
                for (Object element : value) {
                  c.serialize(element instanceof Label ? "not a label" : element, out);
                }
              },
              (c, in) -> {
                throw new SerializationException("Writer-only corrupt-list fixture");
              }));
    }
    return registry.build();
  }

  private byte[] encode(Object value, boolean corruptLabels) throws SerializationException {
    var output = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(
            registry(true, 65536, 4096, corruptLabels), fileSystem, LIMITS)
        .serializeMemoizedToStream(value, output, 256);
    return output.toByteArray();
  }

  private Object decode(byte[] bytes) throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(
            registry(true, 65536, 4096, false), fileSystem, LIMITS)
        .deserializeMemoized(bytes);
  }

  private static Label label(String value) {
    return Label.parseCanonicalUnchecked(value);
  }

  private static BuildOptions options(List<?> plugins) throws Exception {
    var result = BuildOptions.of(ImmutableList.of(JavaOptions.class));
    OptionDefinition.getOptionDefinitions(JavaOptions.class).stream()
        .filter(field -> field.getOptionName().equals("plugin"))
        .findFirst()
        .orElseThrow()
        .setValue(result.get(JavaOptions.class), plugins);
    return result;
  }

  private static Object[] fixture(boolean listsFirst) throws Exception {
    var shared = ImmutableList.of(label("//plugins:first"), label("//plugins:second"));
    var distinct = ImmutableList.copyOf(new ArrayList<>(shared));
    BuildOptions first = options(shared);
    BuildOptions second = options(shared);
    BuildOptions third = options(distinct);
    var mutable = new ArrayList<>(shared);
    BuildOptions fourth = options(mutable);
    var copied = new JavaConfiguration(fourth).getPlugins();
    assertThat(new JavaConfiguration(first).getPlugins()).isSameInstanceAs(shared);
    assertThat(new JavaConfiguration(second).getPlugins()).isSameInstanceAs(shared);
    assertThat(new JavaConfiguration(third).getPlugins()).isSameInstanceAs(distinct);
    assertThat(distinct).isNotSameInstanceAs(shared);
    assertThat(copied).isNotSameInstanceAs(mutable);
    mutable.add(label("//plugins:later"));
    return listsFirst
        ? new Object[] {shared, distinct, copied, first, second, third, fourth}
        : new Object[] {first, second, third, fourth, shared, distinct, copied};
  }

  private static void assertAliases(Object[] restored, boolean listsFirst) {
    int optionsOffset = listsFirst ? 3 : 0;
    int listsOffset = listsFirst ? 0 : 4;
    var first = (BuildOptions) restored[optionsOffset];
    var second = (BuildOptions) restored[optionsOffset + 1];
    var third = (BuildOptions) restored[optionsOffset + 2];
    var fourth = (BuildOptions) restored[optionsOffset + 3];
    Object shared = restored[listsOffset];
    Object distinct = restored[listsOffset + 1];
    Object copied = restored[listsOffset + 2];
    assertThat(first).isEqualTo(second);
    assertThat(first).isNotSameInstanceAs(second);
    assertThat(first.get(JavaOptions.class)).isNotSameInstanceAs(second.get(JavaOptions.class));
    assertThat(first.get(JavaOptions.class).getPluginList()).isSameInstanceAs(shared);
    assertThat(second.get(JavaOptions.class).getPluginList()).isSameInstanceAs(shared);
    assertThat(third.get(JavaOptions.class).getPluginList()).isSameInstanceAs(distinct);
    assertThat(distinct).isEqualTo(shared);
    assertThat(distinct).isNotSameInstanceAs(shared);
    assertThat(copied).isEqualTo(shared);
    assertThat(copied).isNotSameInstanceAs(shared);
    assertThat(fourth.get(JavaOptions.class).getPluginList()).isNotSameInstanceAs(copied);
    assertThat(fourth.get(JavaOptions.class).getPluginList())
        .containsExactly(
            label("//plugins:first"), label("//plugins:second"), label("//plugins:later"))
        .inOrder();
  }

  @Test
  public void nativeImmutableSharingAndMutableCopySurviveBothMemoOrders() throws Exception {
    for (boolean listsFirst : new boolean[] {false, true}) {
      byte[] bytes = encode(fixture(listsFirst), false);
      for (int reader = 0; reader < 3; reader++) {
        assertAliases((Object[]) decode(bytes), listsFirst);
      }
    }
  }

  private byte[] encodeAndForget(List<WeakReference<?>> originals) throws Exception {
    Object[] values = fixture(true);
    originals.add(new WeakReference<>(values));
    for (Object value : values) {
      originals.add(new WeakReference<>(value));
      if (value instanceof BuildOptions options) {
        originals.add(new WeakReference<>(options.get(JavaOptions.class)));
      }
    }
    return encode(values, false);
  }

  @Test
  public void originalOptionsAndNativeCopiedListsCanBeCollectedBeforeRestore() throws Exception {
    var originals = new ArrayList<WeakReference<?>>();
    byte[] bytes = encodeAndForget(originals);
    for (var reference : originals) {
      GcFinalization.awaitClear(reference);
    }
    assertAliases((Object[]) decode(bytes), true);
  }

  @Test
  public void wrongLabelElementsRejectBeforeDispatchAndAfterMemoBackreference() throws Exception {
    var wrong = options(ImmutableList.of("//plugins:not_a_native_label"));
    assertThat(assertThrows(SerializationException.class, () -> encode(wrong, false)))
        .hasMessageThat()
        .contains("label-list element");
    for (boolean listsFirst : new boolean[] {false, true}) {
      byte[] bytes = encode(fixture(listsFirst), true);
      assertThat(assertThrows(SerializationException.class, () -> decode(bytes)))
          .hasMessageThat()
          .contains("label-list element");
    }
  }

  @Test
  public void sharedModeIsSchemaBoundAndInlineModeDoesNotClaimListAliases() throws Exception {
    Object[] source = fixture(false);
    var bytes = new ByteArrayOutputStream();
    NativeAnalysisObjectCodecs.operation(registry(false, 65536, 4096, false), fileSystem, LIMITS)
        .serializeMemoizedToStream(source, bytes, 256);
    assertThrows(SerializationException.class, () -> decode(bytes.toByteArray()));
    Object[] restored =
        (Object[])
            NativeAnalysisObjectCodecs.operation(
                    registry(false, 65536, 4096, false), fileSystem, LIMITS)
                .deserializeMemoized(bytes.toByteArray());
    var plugins = ((BuildOptions) restored[0]).get(JavaOptions.class).getPluginList();
    assertThat(plugins).isEqualTo(restored[4]);
    assertThat(plugins).isNotSameInstanceAs(restored[4]);
    assertThat(optionsCodec(false, 65536, 4096).formatId())
        .isNotEqualTo(optionsCodec(true, 65536, 4096).formatId());
  }

  @Test
  public void labelTextCollectionAndOperationLimitsReject() throws Exception {
    var source = options(ImmutableList.of(label("//p:" + "x".repeat(128))));
    var output = new ByteArrayOutputStream();
    assertThrows(
        SerializationException.class,
        () ->
            NativeAnalysisObjectCodecs.operation(
                    registry(true, 64, 4096, false), fileSystem, LIMITS)
                .serializeMemoizedToStream(source, output, 256));
    byte[] bytes = encode(fixture(false), false);
    for (SerializationLimits limits :
        ImmutableList.of(
            new SerializationLimits(100000, 1, 64, 65536, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 1, 100000, 16L << 20),
            new SerializationLimits(100000, 10000, 64, 65536, 100000, 8))) {
      assertThrows(
          SerializationException.class,
          () ->
              NativeAnalysisObjectCodecs.operation(
                      registry(true, 65536, 4096, false), fileSystem, limits)
                  .deserializeMemoized(bytes));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(bytes, bytes.length - 1)));
  }
}
