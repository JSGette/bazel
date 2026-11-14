// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.PathMapper;
import com.google.devtools.build.lib.packages.semantics.BuildLanguageOptions;
import com.google.devtools.build.lib.packages.semantics.BuildLanguageOptions.Utf8EnforcementMode;
import com.google.devtools.build.lib.skyframe.PrecomputedValue;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.common.options.OptionsParser;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.starlark.java.eval.StarlarkSemantics;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact physical semantics entries and real Bazel option/cache-key behavior. */
@RunWith(JUnit4.class)
public final class NativeSemanticsGraphCodecTest {
  private static final int LIMIT = 65536;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final NativeSemanticsGraphCodec codec =
      new NativeSemanticsGraphCodec(
          new NativeGraphMetadataCodec(
              new InMemoryFileSystem(DigestHashFunction.SHA256), UUID.randomUUID(), LIMIT),
          LIMIT);

  @Test
  public void realBazelDefaultAndParsedOptionsPreserveEntriesAndBuiltinCacheKeys()
      throws Exception {
    for (String[] flags :
        List.of(
            new String[0],
            new String[] {
              "--experimental_builtins_bzl_path=",
                  "--experimental_builtins_injection_override=+foo,-bar",
              "--max_computation_steps=123", "--nested_set_depth_limit=7",
              "--incompatible_enforce_starlark_utf8=error"
            },
            new String[] {
              "--incompatible_enforce_starlark_utf8=off",
              "--experimental_builtins_bzl_path=%workspace%"
            })) {
      OptionsParser options =
          OptionsParser.builder().optionsClasses(BuildLanguageOptions.class).build();
      options.parse(flags);
      BuildLanguageOptions parsed = options.getOptions(BuildLanguageOptions.class);
      StarlarkSemantics original = parsed.toStarlarkSemantics();
      assertThat(original.getClass()).isEqualTo(StarlarkSemantics.class);
      StarlarkSemantics restored = roundTrip(original);
      assertEquivalent(original, restored);
      assertThat(BuildLanguageOptions.stableFingerprint(restored))
          .isEqualTo(BuildLanguageOptions.stableFingerprint(original));
      assertThat(restored.get(BuildLanguageOptions.INCOMPATIBLE_ENFORCE_STARLARK_UTF8))
          .isEqualTo(parsed.getIncompatibleEnforceStarlarkUtf8());
      assertThat(restored.get(BuildLanguageOptions.EXPERIMENTAL_BUILTINS_INJECTION_OVERRIDE))
          .containsExactlyElementsIn(parsed.getExperimentalBuiltinsInjectionOverride())
          .inOrder();
    }
    assertThat(
            codec.decodeKey(codec.encodeKey(PrecomputedValue.STARLARK_SEMANTICS.getKey(), LIMIT)))
        .isSameInstanceAs(PrecomputedValue.STARLARK_SEMANTICS.getKey());
  }

  @Test
  public void exactEntryFactoryDoesNotGuessTypedDefaultsOrDropExplicitEmptyValues()
      throws Exception {
    var flag = new StarlarkSemantics.Key<>("typed_boolean", true);
    var list = new StarlarkSemantics.Key<List<String>>("typed_list", ImmutableList.of("default"));
    var text = new StarlarkSemantics.Key<>("typed_text", "default");
    StarlarkSemantics original =
        StarlarkSemantics.builder()
            .set(flag, false)
            .set(list, ImmutableList.of())
            .set(text, "")
            .set(new StarlarkSemantics.Key<>("integer", 0), Integer.MIN_VALUE)
            .set(new StarlarkSemantics.Key<>("long", 0L), Long.MAX_VALUE)
            .set(
                new StarlarkSemantics.Key<List<String>>("unicode", ImmutableList.of()),
                List.of("", "λ", "😀"))
            .setBool("+normally_true", false)
            .setBool("-normally_false", true)
            .build();
    StarlarkSemantics restored = roundTrip(original);
    assertEquivalent(original, restored);
    assertThat(restored.getNonDefaultValuesForSerialization())
        .containsEntry("typed_boolean", false);
    assertThat(restored.getNonDefaultValuesForSerialization())
        .containsEntry("typed_list", ImmutableList.of());
    assertThat(restored.getNonDefaultValuesForSerialization()).containsEntry("typed_text", "");
    assertThat(restored.get(flag)).isFalse();
    assertThat(restored.get(list)).isEmpty();
    assertThat(restored.get(text)).isEmpty();
    assertThat(roundTrip(StarlarkSemantics.DEFAULT)).isSameInstanceAs(StarlarkSemantics.DEFAULT);
    assertThat(
            StarlarkSemantics.fromNonDefaultValuesForSerialization(
                ImmutableMap.of("z", 1L, "a", 2)))
        .isEqualTo(
            StarlarkSemantics.builder()
                .set(new StarlarkSemantics.Key<>("a", 0), 2)
                .set(new StarlarkSemantics.Key<>("z", 0L), 1L)
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            StarlarkSemantics.fromNonDefaultValuesForSerialization(
                ImmutableMap.of("-flag", false)));
    assertThrows(
        IllegalArgumentException.class,
        () -> StarlarkSemantics.fromNonDefaultValuesForSerialization(ImmutableMap.of("", 1)));
  }

  @Test
  public void actualPathMapperSubclassIsRejectedWithoutInvokingLiveMapping() throws Exception {
    OptionsParser options =
        OptionsParser.builder().optionsClasses(BuildLanguageOptions.class).build();
    StarlarkSemantics original =
        options.getOptions(BuildLanguageOptions.class).toStarlarkSemantics();
    AtomicInteger callbacks = new AtomicInteger();
    PathMapper mapper =
        path -> {
          callbacks.incrementAndGet();
          return path;
        };
    StarlarkSemantics runtime = mapper.storeIn(original);
    assertThat(runtime.getClass()).isNotEqualTo(StarlarkSemantics.class);
    assertThat(runtime.getBuiltinManagerCacheKey()).isSameInstanceAs(original);
    assertThat(
            assertThrows(
                IOException.class, () -> codec.encodeValue(new PrecomputedValue(runtime), LIMIT)))
        .hasMessageThat()
        .contains("subclass/cache-key");
    assertThat(callbacks.get()).isEqualTo(0);
  }

  @Test
  public void unknownCallbacksMutableListsAndWrongListElementsAreRejected() throws Exception {
    AtomicInteger callbacks = new AtomicInteger();
    Runnable callback = callbacks::incrementAndGet;
    for (Object unsupported :
        List.of(callback, new ArrayList<>(List.of("mutable")), ImmutableList.of(1), 1.5)) {
      StarlarkSemantics semantics =
          StarlarkSemantics.builder()
              .set(new StarlarkSemantics.Key<Object>("unsupported", "absent"), unsupported)
              .build();
      assertThrows(
          IOException.class, () -> codec.encodeValue(new PrecomputedValue(semantics), LIMIT));
    }
    assertThat(callbacks.get()).isEqualTo(0);
  }

  @Test
  public void malformedOrderingBooleanEnumCountsAndUtf8FailClosed() throws Exception {
    byte[] bool =
        codec.encodeValue(
            new PrecomputedValue(StarlarkSemantics.builder().setBool("-a", true).build()), LIMIT);
    for (int invalid : new int[] {0, 2}) {
      byte[] corrupted = bool.clone();
      corrupted[corrupted.length - 1] = (byte) invalid;
      assertThrows(IOException.class, () -> codec.decodeValue(corrupted));
    }
    byte[] count = bool.clone();
    ByteBuffer.wrap(count).putInt(6, Integer.MAX_VALUE);
    assertThrows(IOException.class, () -> codec.decodeValue(count));
    byte[] utf8 = bool.clone();
    utf8[14] = (byte) 0xff;
    assertThrows(IOException.class, () -> codec.decodeValue(utf8));
    assertThrows(IOException.class, () -> codec.decodeValue(Arrays.copyOf(bool, bool.length - 1)));
    assertThrows(IOException.class, () -> codec.decodeValue(Arrays.copyOf(bool, bool.length + 1)));
    assertThrows(IOException.class, () -> codec.decodeValue(booleanEntries("-z", "-a")));
    assertThrows(IOException.class, () -> codec.decodeValue(booleanEntries("-a", "-a")));
    assertThrows(IOException.class, () -> codec.decodeValue(booleanEntries("")));
    byte[] mode =
        codec.encodeValue(
            new PrecomputedValue(
                StarlarkSemantics.builder()
                    .set(
                        BuildLanguageOptions.INCOMPATIBLE_ENFORCE_STARLARK_UTF8,
                        Utf8EnforcementMode.ERROR)
                    .build()),
            LIMIT);
    mode[mode.length - 1] = 3;
    assertThrows(IOException.class, () -> codec.decodeValue(mode));
    byte[] list =
        codec.encodeValue(
            new PrecomputedValue(
                StarlarkSemantics.builder()
                    .set(
                        new StarlarkSemantics.Key<List<String>>(
                            "list", ImmutableList.of("default")),
                        ImmutableList.of())
                    .build()),
            LIMIT);
    ByteBuffer.wrap(list).putInt(list.length - 4, Integer.MAX_VALUE);
    assertThrows(IOException.class, () -> codec.decodeValue(list));
  }

  @Test
  public void precomputedSemanticsSurvivesColdGraphAndNativeVersionChange() throws Exception {
    var path = temporary.getRoot().toPath().resolve("semantics.sqlite");
    try (var graph =
        new DiskBackedProcessableGraph(
            path, codec, new DiskBackedProcessableGraph.Limits(8L << 20, LIMIT, LIMIT))) {
      WeakReference<?> original = publish(graph);
      GcFinalization.awaitClear(original);
      var entry = graph.getIfPresent(PrecomputedValue.STARLARK_SEMANTICS.getKey());
      StarlarkSemantics restored = (StarlarkSemantics) ((PrecomputedValue) entry.getValue()).get();
      assertThat(restored.getBool("-cold_flag")).isTrue();
      assertThat(entry.getVersion()).isEqualTo(IntVersion.of(1));
      entry.markDirty(NodeEntry.DirtyType.CHANGE);
      entry.addReverseDepAndCheckIfDone(null);
      entry.markRebuilding();
      entry.setValue(new PrecomputedValue(StarlarkSemantics.DEFAULT), IntVersion.of(2), null);
      assertThat(entry.getVersion()).isEqualTo(IntVersion.of(2));
    }
    try (var graph =
        new DiskBackedProcessableGraph(
            path, codec, new DiskBackedProcessableGraph.Limits(8L << 20, LIMIT, LIMIT))) {
      var entry = graph.getIfPresent(PrecomputedValue.STARLARK_SEMANTICS.getKey());
      assertThat(((PrecomputedValue) entry.getValue()).get())
          .isSameInstanceAs(StarlarkSemantics.DEFAULT);
      assertThat(entry.getVersion()).isEqualTo(IntVersion.of(2));
    }
  }

  private static WeakReference<?> publish(DiskBackedProcessableGraph graph) throws Exception {
    var key = PrecomputedValue.STARLARK_SEMANTICS.getKey();
    var entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    entry.addReverseDepAndCheckIfDone(null);
    entry.markRebuilding();
    var semantics = StarlarkSemantics.builder().setBool("-cold_flag", true).build();
    entry.setValue(new PrecomputedValue(semantics), IntVersion.of(1), null);
    return new WeakReference<>(semantics);
  }

  @Test
  public void encodedCeilingsAndMalformedJavaTextFailBeforePublication() throws Exception {
    for (String value : List.of("x".repeat(1024), "\ud800")) {
      StarlarkSemantics semantics =
          StarlarkSemantics.builder().set(new StarlarkSemantics.Key<>("text", ""), value).build();
      assertThrows(
          IOException.class, () -> codec.encodeValue(new PrecomputedValue(semantics), 256));
    }
    assertThrows(IOException.class, () -> codec.decodeValue(new byte[LIMIT + 1]));
    assertThrows(
        IOException.class, () -> codec.encodeKey(PrecomputedValue.STARLARK_SEMANTICS.getKey(), 5));
  }

  private static byte[] booleanEntries(String... names) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var out = new DataOutputStream(bytes)) {
      out.writeInt(0x53574d31);
      out.writeByte(2);
      out.writeByte(1);
      out.writeInt(names.length);
      for (String name : names) {
        byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
        out.writeInt(encoded.length);
        out.write(encoded);
        out.writeByte(0);
        out.writeBoolean(true);
      }
    }
    return bytes.toByteArray();
  }

  private StarlarkSemantics roundTrip(StarlarkSemantics value) throws IOException {
    return (StarlarkSemantics)
        ((PrecomputedValue)
                codec.decodeValue(codec.encodeValue(new PrecomputedValue(value), LIMIT)))
            .get();
  }

  private static void assertEquivalent(StarlarkSemantics original, StarlarkSemantics restored) {
    assertThat(restored).isEqualTo(original);
    assertThat(restored.hashCode()).isEqualTo(original.hashCode());
    assertThat(restored.getNonDefaultValuesForSerialization())
        .isEqualTo(original.getNonDefaultValuesForSerialization());
    assertThat(restored.getNonDefaultValuesForSerialization().keySet())
        .containsExactlyElementsIn(original.getNonDefaultValuesForSerialization().keySet())
        .inOrder();
    assertThat(restored.getBuiltinManagerCacheKey()).isSameInstanceAs(restored);
  }
}
