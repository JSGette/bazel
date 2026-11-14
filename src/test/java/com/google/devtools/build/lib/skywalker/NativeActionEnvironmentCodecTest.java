// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionEnvironment;
import com.google.devtools.build.lib.actions.ActionEnvironment.SerializationKind;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Exact native environment layers, shared identities, and bounded malformed-record rejection. */
@RunWith(JUnit4.class)
public final class NativeActionEnvironmentCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 128, 65536, 1000000, 32L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private ObjectCodecRegistry.Builder registry() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), "a".repeat(64)));
    NativeActionEnvironmentCodec.registerWith(registry);
    return registry;
  }

  private NativeAnalysisObjectCodecs.Operation operation() throws SerializationException {
    return NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, LIMITS);
  }

  private byte[] encode(Object value) throws Exception {
    var bytes = new ByteArrayOutputStream();
    operation().serializeMemoizedToStream(value, bytes, 256);
    return bytes.toByteArray();
  }

  @Test
  public void nativeLayersKeepEqualityFingerprintOrderingAndAllResolutionRules() throws Exception {
    var base =
        ActionEnvironment.create(
            ImmutableMap.of("FIXED", "fixed", "BOTH", "fixed", "DROP", "fixed"),
            ImmutableSet.of("INHERITED", "BOTH", "INHERITED_DROP"),
            ImmutableSet.of("DROP", "INHERITED_DROP", "EXISTING_DROP", "REVIVE"));
    var overlay =
        base.withAdditionalFixedVariables(ImmutableMap.of("REVIVE", "back", "FIXED", "new"));
    var layered =
        overlay.withAdditionalFixedVariables(ImmutableMap.of("FIXED", "last", "BOTH", "overlay"));
    for (ActionEnvironment source : List.of(ActionEnvironment.EMPTY, base, overlay, layered)) {
      var restored = (ActionEnvironment) operation().deserializeMemoized(encode(source));
      assertThat(restored.getClass()).isEqualTo(source.getClass());
      assertThat(restored).isEqualTo(source);
      assertThat(restored.hashCode()).isEqualTo(source.hashCode());
      assertThat(restored.estimatedSize()).isEqualTo(source.estimatedSize());
      assertThat(restored.getFixedEnv().entrySet())
          .containsExactlyElementsIn(source.getFixedEnv().entrySet())
          .inOrder();
      assertThat(restored.getInheritedEnv())
          .containsExactlyElementsIn(source.getInheritedEnv())
          .inOrder();
      assertThat(restored.getUnsetEnv()).containsExactlyElementsIn(source.getUnsetEnv()).inOrder();
      assertThat(fingerprint(restored)).isEqualTo(fingerprint(source));
      for (var client :
          List.of(
              ImmutableMap.<String, String>of(),
              ImmutableMap.of(
                  "INHERITED", "client", "BOTH", "client", "INHERITED_DROP", "client"))) {
        var expected =
            new HashMap<>(ImmutableMap.of("EXISTING", "before", "EXISTING_DROP", "before"));
        var actual = new HashMap<>(expected);
        source.resolve(expected, client);
        restored.resolve(actual, client);
        assertThat(actual).isEqualTo(expected);
      }
    }
    var restored = (ActionEnvironment) operation().deserializeMemoized(encode(layered));
    var result = new HashMap<String, String>();
    restored.resolve(result, ImmutableMap.of("INHERITED", "client", "BOTH", "client"));
    assertThat(result)
        .containsExactly(
            "FIXED", "last", "BOTH", "client", "INHERITED", "client", "REVIVE", "back");
    assertThat(operation().deserializeMemoized(encode(ActionEnvironment.EMPTY)))
        .isSameInstanceAs(ActionEnvironment.EMPTY);
  }

  @Test
  public void oneMemoPreservesSharedBasesFieldsAndDistinctEqualEnvironmentOccurrences()
      throws Exception {
    var base =
        ActionEnvironment.create(
            ImmutableMap.of("A", "one"), ImmutableSet.of("B"), ImmutableSet.of("C"));
    var fixed = base.serializationFixedVariables();
    var inherited = base.getInheritedEnv();
    var unset = (ImmutableSortedSet<String>) base.getUnsetEnv();
    var equal = ActionEnvironment.fromSerialization(fixed, inherited, unset);
    assertThat(equal).isEqualTo(base);
    assertThat(equal).isNotSameInstanceAs(base);
    var overlay = ImmutableMap.of("D", "two");
    var first = ActionEnvironment.compoundFromSerialization(base, overlay);
    var second = ActionEnvironment.compoundFromSerialization(base, overlay);
    var input = new Object[] {base, first, second, equal, fixed, inherited, unset, overlay};
    var restored = (Object[]) operation().deserializeMemoized(encode(input));
    var restoredBase = (ActionEnvironment) restored[0];
    var restoredFirst = (ActionEnvironment) restored[1];
    var restoredSecond = (ActionEnvironment) restored[2];
    var restoredEqual = (ActionEnvironment) restored[3];
    assertThat(restoredFirst.serializationBase()).isSameInstanceAs(restoredBase);
    assertThat(restoredSecond.serializationBase()).isSameInstanceAs(restoredBase);
    assertThat(restoredFirst).isEqualTo(restoredSecond);
    assertThat(restoredFirst).isNotSameInstanceAs(restoredSecond);
    assertThat(restoredBase).isEqualTo(restoredEqual);
    assertThat(restoredBase).isNotSameInstanceAs(restoredEqual);
    assertThat(restoredBase.serializationFixedVariables()).isSameInstanceAs(restored[4]);
    assertThat(restoredEqual.serializationFixedVariables()).isSameInstanceAs(restored[4]);
    assertThat(restoredBase.getInheritedEnv()).isSameInstanceAs(restored[5]);
    assertThat(restoredBase.getUnsetEnv()).isSameInstanceAs(restored[6]);
    assertThat(restoredFirst.serializationFixedVariables()).isSameInstanceAs(restored[7]);
    assertThat(restoredSecond.serializationFixedVariables()).isSameInstanceAs(restored[7]);
  }

  @Test
  public void originalEnvironmentCollectsBeforeFreshReadersReconstructIt() throws Exception {
    Forgotten record = forget();
    GcFinalization.awaitClear(record.original());
    for (int i = 0; i < 3; i++) {
      var restored = (ActionEnvironment) operation().deserializeMemoized(record.bytes());
      assertThat(fingerprint(restored)).isEqualTo(record.fingerprint());
      assertThat(restored.serializationKind()).isEqualTo(SerializationKind.COMPOUND);
      assertThat(restored.serializationBase().serializationKind())
          .isEqualTo(SerializationKind.SIMPLE);
    }
  }

  private record Forgotten(
      byte[] bytes, String fingerprint, WeakReference<ActionEnvironment> original) {}

  private Forgotten forget() throws Exception {
    ActionEnvironment value =
        ActionEnvironment.create(
                ImmutableMap.of("DETACHED", "first"),
                ImmutableSet.of("UNSET_ELSEWHERE"),
                ImmutableSet.of("REMOVED"))
            .withAdditionalFixedVariables(ImmutableMap.of("DETACHED", "last"));
    return new Forgotten(encode(value), fingerprint(value), new WeakReference<>(value));
  }

  @Test
  public void unknownTagsTruncationAndUnsupportedContainersFailClosed() throws Exception {
    byte[] empty = encode(ActionEnvironment.EMPTY);
    var in = CodedInputStream.newInstance(empty);
    in.readUInt32();
    empty[in.getTotalBytesRead()] = 3;
    assertThat(
            assertThrows(
                SerializationException.class, () -> operation().deserializeMemoized(empty)))
        .hasMessageThat()
        .contains("Unknown native action environment tag");
    byte[] bytes = encode(ActionEnvironment.create(ImmutableMap.of("A", "value")));
    for (int length : new int[] {0, 1, bytes.length / 2, bytes.length - 1}) {
      byte[] truncated = Arrays.copyOf(bytes, length);
      assertThrows(SerializationException.class, () -> operation().deserializeMemoized(truncated));
    }
    assertThrows(
        SerializationException.class,
        () -> encode(ImmutableSortedSet.<String>reverseOrder().add("a", "b").build()));
    assertThrows(SerializationException.class, () -> encode(ImmutableSortedSet.of(1, 2)));
    assertThrows(
        SerializationException.class,
        () -> encode(ActionEnvironment.create(ImmutableMap.of("A", "x".repeat(65537)))));
    assertThrows(
        SerializationException.class,
        () -> encode(ActionEnvironment.create(ImmutableMap.of("A", "bad\ud800"))));
  }

  @Test
  public void sortedUnsetLengthAndOrderingRejectBeforeContainerOrDuplicatePublication()
      throws Exception {
    byte[] bytes = encode(ImmutableSortedSet.of("a", "b"));
    var in = CodedInputStream.newInstance(bytes);
    int tag = in.readUInt32();
    var malformed = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(malformed);
    out.writeUInt32NoTag(tag);
    out.writeUInt32NoTag(Integer.MAX_VALUE);
    out.flush();
    var reader = operation();
    assertThrows(
        SerializationException.class, () -> reader.deserializeMemoized(malformed.toByteArray()));
    assertThat(reader.snapshot().collectionEntries()).isEqualTo(0);
    for (List<String> values : List.of(List.of("a", "a"), List.of("b", "a"))) {
      var registry = registry();
      registry.add(new MalformedSortedStringsCodec(values));
      var writer = NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS);
      var output = new ByteArrayOutputStream();
      writer.serializeMemoizedToStream(ImmutableSortedSet.of("a", "b"), output, 256);
      assertThat(
              assertThrows(
                  SerializationException.class,
                  () -> operation().deserializeMemoized(output.toByteArray())))
          .hasMessageThat()
          .contains("Unordered, duplicate");
    }
  }

  @Test
  public void actualLayerDepthIsCheckedEvenWhenMemoBackreferencesHideReadRecursion()
      throws Exception {
    Object[] layers = new Object[65];
    ActionEnvironment current = ActionEnvironment.create(ImmutableMap.of("A", "base"));
    layers[0] = current;
    for (int i = 1; i < layers.length; i++) {
      current = ActionEnvironment.compoundFromSerialization(current, ImmutableMap.of("A", "v" + i));
      layers[i] = current;
    }
    ActionEnvironment deepest = current;
    assertThrows(SerializationException.class, () -> encode(deepest));
    var registry = registry();
    registry.add(new UncheckedLayerWriter());
    var output = new ByteArrayOutputStream();
    var writer = NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS);
    writer.serializeMemoizedToStream(layers, output, 256);
    assertThat(writer.snapshot().peakDepth()).isLessThan(10);
    var reader = operation();
    assertThat(
            assertThrows(
                SerializationException.class,
                () -> reader.deserializeMemoized(output.toByteArray())))
        .hasMessageThat()
        .contains("layer depth exceeds limit");
    assertThat(reader.snapshot().peakDepth()).isLessThan(10);
  }

  @Test
  public void collectionBudgetsAndUnboundedEntryPointsCannotBypassAdmission() throws Exception {
    byte[] bytes = encode(ImmutableSortedSet.of("a", "b", "c"));
    var small = new SerializationLimits(100, 100, 20, 2, 100, 10000);
    var reader = NativeAnalysisObjectCodecs.operation(registry().build(), fileSystem, small);
    assertThrows(SerializationException.class, () -> reader.deserializeMemoized(bytes));
    assertThat(reader.snapshot().collectionEntries()).isEqualTo(0);
    var unbounded = new ObjectCodecs(registry().build());
    assertThrows(
        SerializationException.class,
        () -> unbounded.deserializeMemoized(encode(ActionEnvironment.EMPTY)));
  }

  private static String fingerprint(ActionEnvironment environment) {
    var fingerprint = new Fingerprint();
    environment.addTo(fingerprint);
    return fingerprint.hexDigestAndReset();
  }

  /** Test-only producer of invalid data with the same finite registry tags. */
  @SuppressWarnings("rawtypes")
  private record MalformedSortedStringsCodec(List<String> values)
      implements ObjectCodec<ImmutableSortedSet> {
    @Override
    public Class<ImmutableSortedSet> getEncodedClass() {
      return ImmutableSortedSet.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, ImmutableSortedSet ignored, CodedOutputStream out)
        throws SerializationException, IOException {
      out.writeUInt32NoTag(values.size());
      for (String value : values) {
        context.serialize(value, out);
      }
    }

    @Override
    public ImmutableSortedSet deserialize(DeserializationContext context, CodedInputStream in) {
      throw new UnsupportedOperationException();
    }
  }

  /** Models an untrusted producer; it does not apply the production layer-depth guard. */
  private static final class UncheckedLayerWriter implements ObjectCodec<ActionEnvironment> {
    @Override
    public Class<ActionEnvironment> getEncodedClass() {
      return ActionEnvironment.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, ActionEnvironment value, CodedOutputStream out)
        throws SerializationException, IOException {
      SerializationKind kind = value.serializationKind();
      out.writeUInt32NoTag(kind.ordinal());
      if (kind == SerializationKind.EMPTY) {
        return;
      }
      context.serialize(value.serializationFixedVariables(), out);
      if (kind == SerializationKind.COMPOUND) {
        context.serialize(value.serializationBase(), out);
      } else {
        context.serialize(value.getInheritedEnv(), out);
        context.serialize(value.getUnsetEnv(), out);
      }
    }

    @Override
    public ActionEnvironment deserialize(DeserializationContext context, CodedInputStream in) {
      throw new UnsupportedOperationException();
    }
  }
}
