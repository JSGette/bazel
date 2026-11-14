// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CompilationMode;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.config.Fragment;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider.StrictActionEnvConfiguration;
import com.google.devtools.build.lib.rules.android.BazelAndroidConfiguration;
import com.google.devtools.build.lib.rules.config.ConfigFeatureFlagConfiguration;
import com.google.devtools.build.lib.rules.objc.ObjcCommandLineOptions;
import com.google.devtools.build.lib.rules.objc.ObjcConfiguration;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native scalar behavior, occurrence identity, and refusal before unadmitted reconstruction. */
@RunWith(JUnit4.class)
public final class NativeConfigurationFragmentsCodecTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(1000, 1000, 16, 1024, 1024, 1L << 20);
  private static final ImmutableList<Class<? extends FragmentOptions>> OPTION_CLASSES =
      ImmutableList.of(
          CoreOptions.class, ObjcCommandLineOptions.class, BazelAndroidConfiguration.Options.class);

  private static ObjectCodecs codecs() {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeConfigurationFragmentsCodec.registerWith(registry);
    registry.add(new FragmentArrayCodec());
    return new ObjectCodecs(registry.build());
  }

  private static byte[] encode(Object value) throws SerializationException {
    var out = new ByteArrayOutputStream();
    codecs().serializeMemoizedToStream(value, out, 256, LIMITS.newAdmission());
    return out.toByteArray();
  }

  private static Object decode(byte[] bytes) throws SerializationException {
    return codecs().deserializeMemoized(bytes, LIMITS.newAdmission());
  }

  private static BuildOptions options(CompilationMode mode, int mask) throws Exception {
    return BuildOptions.of(
        OPTION_CLASSES,
        "--compilation_mode=" + mode,
        "--device_debug_entitlements=" + bit(mask, 0),
        "--incompatible_disallow_sdk_frameworks_attributes=" + bit(mask, 1),
        "--incompatible_objc_alwayslink_by_default=" + bit(mask, 2),
        "--incompatible_strip_executable_safely=" + bit(mask, 3),
        "--incompatible_builtin_objc_strip_action=" + bit(mask, 4),
        "--incompatible_remove_ctx_objc_fragment=" + bit(mask, 5),
        "--merge_android_manifest_permissions=" + bit(mask, 0));
  }

  private static boolean bit(int mask, int index) {
    return (mask & (1 << index)) != 0;
  }

  @Test
  public void nativeFieldlessAndAndroidBehaviorSurvivesFreshConstruction() throws Exception {
    for (int mask : new int[] {0, 1}) {
      BuildOptions options = options(CompilationMode.FASTBUILD, mask);
      for (Fragment original :
          ImmutableList.of(
              new StrictActionEnvConfiguration(options),
              new ConfigFeatureFlagConfiguration(options),
              new BazelAndroidConfiguration(options))) {
        Fragment restored = (Fragment) decode(encode(original));
        assertThat(restored.getClass()).isEqualTo(original.getClass());
        assertThat(restored).isNotSameInstanceAs(original);
        assertThat(restored.isImmutable()).isTrue();
        assertThat(restored.isAcyclic()).isTrue();
        assertThat(restored.shouldInclude()).isEqualTo(original.shouldInclude());
        if (restored instanceof BazelAndroidConfiguration android) {
          assertThat(android.getMergeAndroidManifestPermissions()).isEqualTo(bit(mask, 0));
        }
      }
    }
  }

  @Test
  public void everyObjcScalarCombinationPreservesNativeBehaviorAndHiddenOptState()
      throws Exception {
    for (CompilationMode mode : CompilationMode.values()) {
      for (int mask = 0; mask < 64; mask++) {
        var original = new ObjcConfiguration(options(mode, mask));
        var restored = (ObjcConfiguration) decode(encode(original));
        assertThat(restored.getCompilationMode()).isSameInstanceAs(mode);
        assertThat(restored.deviceDebugEntitlementsForSerialization()).isEqualTo(bit(mask, 0));
        assertThat(restored.useDeviceDebugEntitlements())
            .isEqualTo(original.useDeviceDebugEntitlements());
        assertThat(restored.getCoptsForCompilationMode())
            .containsExactlyElementsIn(original.getCoptsForCompilationMode())
            .inOrder();
        assertThat(restored.disallowSdkFrameworksAttributes()).isEqualTo(bit(mask, 1));
        assertThat(restored.alwayslinkByDefault()).isEqualTo(bit(mask, 2));
        assertThat(restored.stripExecutableSafely()).isEqualTo(bit(mask, 3));
        assertThat(restored.builtinObjcStripAction()).isEqualTo(bit(mask, 4));
        assertThat(restored.shouldInclude()).isEqualTo(!bit(mask, 5));
        assertThat(encode(restored)).isEqualTo(encode(original));
      }
    }
  }

  @Test
  public void oneMemoPreservesSharedAndDistinctSameStateNativeOccurrences() throws Exception {
    BuildOptions options = options(CompilationMode.OPT, 63);
    Fragment[] input = {
      new StrictActionEnvConfiguration(options), new StrictActionEnvConfiguration(options),
      new ConfigFeatureFlagConfiguration(options), new ConfigFeatureFlagConfiguration(options),
      new BazelAndroidConfiguration(options), new BazelAndroidConfiguration(options),
      new ObjcConfiguration(options), new ObjcConfiguration(options)
    };
    var repeated = new Fragment[input.length * 2];
    System.arraycopy(input, 0, repeated, 0, input.length);
    System.arraycopy(input, 0, repeated, input.length, input.length);
    byte[] bytes = encode(repeated);
    for (int attempt = 0; attempt < 3; attempt++) {
      var restored = (Fragment[]) decode(bytes);
      for (int i = 0; i < input.length; i++) {
        assertThat(restored[i].getClass()).isEqualTo(input[i].getClass());
        assertThat(restored[i]).isSameInstanceAs(restored[i + input.length]);
        assertThat(restored[i]).isNotSameInstanceAs(input[i]);
      }
      for (int i = 0; i < input.length; i += 2) {
        assertThat(restored[i]).isNotSameInstanceAs(restored[i + 1]);
        assertThat(restored[i].equals(restored[i + 1])).isFalse();
      }
    }
  }

  private record Forgotten(byte[] bytes, ImmutableList<WeakReference<Fragment>> originals) {}

  private static Forgotten forget() throws Exception {
    BuildOptions options = options(CompilationMode.DBG, 21);
    Fragment[] fragments = {
      new StrictActionEnvConfiguration(options), new ConfigFeatureFlagConfiguration(options),
      new BazelAndroidConfiguration(options), new ObjcConfiguration(options)
    };
    var originals = ImmutableList.<WeakReference<Fragment>>builder();
    for (Fragment fragment : fragments) {
      originals.add(new WeakReference<>(fragment));
    }
    return new Forgotten(encode(fragments), originals.build());
  }

  @Test
  public void allOriginalFragmentsCollectBeforeIndependentReadersRestoreThem() throws Exception {
    Forgotten record = forget();
    for (var original : record.originals()) {
      GcFinalization.awaitClear(original);
    }
    for (int attempt = 0; attempt < 3; attempt++) {
      var restored = (Fragment[]) decode(record.bytes());
      assertThat(restored[0].getClass()).isEqualTo(StrictActionEnvConfiguration.class);
      assertThat(restored[1].getClass()).isEqualTo(ConfigFeatureFlagConfiguration.class);
      assertThat(((BazelAndroidConfiguration) restored[2]).getMergeAndroidManifestPermissions())
          .isTrue();
      var objc = (ObjcConfiguration) restored[3];
      assertThat(objc.getCompilationMode()).isEqualTo(CompilationMode.DBG);
      assertThat(objc.deviceDebugEntitlementsForSerialization()).isTrue();
      assertThat(objc.alwayslinkByDefault()).isTrue();
      assertThat(objc.builtinObjcStripAction()).isTrue();
      assertThat(objc.shouldInclude()).isTrue();
    }
  }

  @Test
  public void unknownFragmentImplementationsAndSubclassesAreRejected() throws Exception {
    BuildOptions options = options(CompilationMode.DBG, 0);
    for (Fragment unsupported :
        ImmutableList.of(
            new Fragment() {},
            new StrictActionEnvConfiguration(options) {},
            new BazelAndroidConfiguration(options) {},
            new ObjcConfiguration(options) {})) {
      assertThat(assertThrows(SerializationException.class, () -> encode(unsupported)))
          .hasMessageThat()
          .contains("Unsupported native configuration fragment implementation");
    }
  }

  @Test
  public void malformedTagsEnumsBooleansTruncationAndTrailingDataFailClosed() throws Exception {
    byte[] valid = encode(new ObjcConfiguration(options(CompilationMode.DBG, 21)));
    var input = CodedInputStream.newInstance(valid);
    input.readUInt32(); // Registry tag; the fragment body starts next.
    int start = input.getTotalBytesRead();
    for (int[] mutation : new int[][] {{start, 4}, {start + 1, 3}, {start + 2, 2}}) {
      byte[] malformed = valid.clone();
      malformed[mutation[0]] = (byte) mutation[1];
      assertThrows(SerializationException.class, () -> decode(malformed));
    }
    for (int length : new int[] {0, 1, valid.length / 2, valid.length - 1}) {
      byte[] truncated = Arrays.copyOf(valid, length);
      assertThrows(SerializationException.class, () -> decode(truncated));
    }
    assertThrows(
        SerializationException.class, () -> decode(Arrays.copyOf(valid, valid.length + 1)));
  }

  @Test
  public void allocationAndMemoLimitsApplyBeforeConstructingAdditionalOccurrences()
      throws Exception {
    byte[] objc = encode(new ObjcConfiguration(options(CompilationMode.OPT, 1)));
    Admission exact = new SerializationLimits(1, 1, 1, 1, 1, 32).newAdmission();
    assertThat(codecs().deserializeMemoized(objc, exact)).isInstanceOf(ObjcConfiguration.class);
    assertThat(exact.snapshot().objects()).isEqualTo(1);
    assertThat(exact.snapshot().allocationBytes()).isEqualTo(32);
    Admission shortBytes = new SerializationLimits(1, 1, 1, 1, 1, 31).newAdmission();
    assertThrows(
        SerializationException.class, () -> codecs().deserializeMemoized(objc, shortBytes));
    assertThat(shortBytes.snapshot().allocationBytes()).isEqualTo(0);

    var shared = new StrictActionEnvConfiguration(options(CompilationMode.DBG, 0));
    var occurrences = new Fragment[256];
    Arrays.fill(occurrences, shared);
    Admission sharedLimit = new SerializationLimits(3, 2, 2, 256, 256, 2080).newAdmission();
    var restored = (Fragment[]) codecs().deserializeMemoized(encode(occurrences), sharedLimit);
    for (Fragment fragment : restored) {
      assertThat(fragment).isSameInstanceAs(restored[0]);
    }
    assertThat(sharedLimit.snapshot().memoReservations()).isEqualTo(2);
    assertThat(sharedLimit.snapshot().objects()).isEqualTo(3);
    assertThat(sharedLimit.snapshot().allocationBytes()).isEqualTo(2080);
    byte[] distinct =
        encode(new Fragment[] {shared, StrictActionEnvConfiguration.fromSerialization()});
    Admission tooFewMemoEntries = new SerializationLimits(10, 2, 2, 256, 256, 10000).newAdmission();
    assertThrows(
        SerializationException.class,
        () -> codecs().deserializeMemoized(distinct, tooFewMemoEntries));
    assertThat(tooFewMemoEntries.snapshot().allocationBytes()).isEqualTo(48);
    assertThrows(SerializationException.class, () -> codecs().deserializeMemoized(objc));
  }

  /** Bounded test envelope: every element uses the same native fragment codec and memo. */
  private static final class FragmentArrayCodec implements ObjectCodec<Fragment[]> {
    @Override
    public Class<Fragment[]> getEncodedClass() {
      return Fragment[].class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, Fragment[] values, CodedOutputStream out)
        throws SerializationException, IOException {
      context.getDependency(Admission.class).reserveCollection(values.length, 8, 16);
      out.writeUInt32NoTag(values.length);
      for (Fragment value : values) {
        context.serialize(value, out);
      }
    }

    @Override
    public Fragment[] deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      int length = in.readUInt32();
      int remaining = in.getBytesUntilLimit();
      if (length < 0 || remaining < 0 || length > remaining) {
        throw new SerializationException("Invalid test fragment array length");
      }
      context.getDependency(Admission.class).reserveCollection(length, 8, 16);
      var values = new Fragment[length];
      for (int i = 0; i < length; i++) {
        Object value = context.deserialize(in);
        if (!(value instanceof Fragment fragment)) {
          throw new SerializationException("Expected native fragment");
        }
        values[i] = fragment;
      }
      return values;
    }
  }
}
