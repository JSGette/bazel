// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.apple.AppleCommandLineOptions;
import com.google.devtools.build.lib.rules.apple.AppleConfiguration;
import com.google.devtools.build.lib.rules.apple.AppleConfiguration.AppleCpus;
import com.google.devtools.build.lib.rules.apple.DottedVersion;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import net.starlark.java.eval.EvalException;

/**
 * Exact Apple fragment and CPU snapshot fields in the enclosing bounded local memo.
 *
 * <p>Compose with common analysis codecs and NativeBuildOptionsCodec with collection memoization
 * enabled. Its finite DottedVersion/Option handlers preserve actual versions unwrapped by the
 * native constructor, including distinct instances with equal comparison values. CPU defaults and
 * cached flag values are never recomputed from current options or the host. Native options-based
 * fragment equality remains unchanged; the memo preserves distinct snapshots even if they compare
 * equal. The enclosing authenticated format binds schema/runtime. No configuration pager or
 * complete JVM heap accounting is enabled by this prerequisite.
 */
public final class NativeAppleConfigurationCodec implements ObjectCodec<AppleConfiguration> {
  public static final String FORMAT = "strict-native-apple-fragment-v1";

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeAppleConfigurationCodec());
    registry.add(new AppleCpusCodec());
  }

  @Override
  public Class<AppleConfiguration> getEncodedClass() {
    return AppleConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext c, AppleConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c);
    if (value.getClass() != AppleConfiguration.class) {
      throw invalid("Unsupported native Apple fragment implementation");
    }
    if (value.getApplePlatformType() == null
        || value.getXcodeConfigLabel() == null
        || value.getOptions() == null
        || value.appleCpusForSerialization() == null) {
      throw invalid("Unsupported null native Apple fragment field");
    }
    try {
      c.serialize(value.getApplePlatformType(), out);
      c.serialize(value.getXcodeConfigLabel(), out);
      c.serialize(value.getOptions(), out);
      c.serialize(value.appleCpusForSerialization(), out);
      c.serialize(value.getXcodeVersionFlag(), out);
      c.serialize(value.iosMinimumOsFlag(), out);
      c.serialize(value.macOsMinimumOsFlag(), out);
      c.serialize(value.tvOsMinimumOsFlag(), out);
      c.serialize(value.watchOsMinimumOsFlag(), out);
      int flags =
          (value.shouldPreferMutualXcode() ? 1 : 0)
              | (value.includeXcodeExecRequirementsFlag() ? 2 : 0)
              | (value.disableAppleFragmentForSerialization() ? 4 : 0);
      out.writeUInt32NoTag(flags);
    } catch (EvalException e) {
      throw new SerializationException("Could not read exact native Apple fragment state", e);
    }
  }

  @Override
  public AppleConfiguration deserialize(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    admission(c);
    String platform = read(c, in, String.class);
    Label xcodeConfig = read(c, in, Label.class);
    AppleCommandLineOptions options = read(c, in, AppleCommandLineOptions.class);
    AppleCpus cpus = read(c, in, AppleCpus.class);
    String xcodeVersion = nullable(c, in, String.class);
    DottedVersion ios = nullable(c, in, DottedVersion.class);
    DottedVersion macos = nullable(c, in, DottedVersion.class);
    DottedVersion tvos = nullable(c, in, DottedVersion.class);
    DottedVersion watchos = nullable(c, in, DottedVersion.class);
    int flags = in.readUInt32();
    if ((flags & ~7) != 0) {
      throw invalid("Unknown native Apple fragment flags");
    }
    admission(c).reserveBytes(104);
    return AppleConfiguration.fromSerialization(
        platform,
        xcodeConfig,
        options,
        cpus,
        xcodeVersion,
        ios,
        macos,
        tvos,
        watchos,
        (flags & 1) != 0,
        (flags & 2) != 0,
        (flags & 4) != 0);
  }

  private static ImmutableList<String> cpus(ImmutableList<?> value) throws SerializationException {
    if (value == null || value.isEmpty()) {
      throw invalid("Native Apple CPU snapshot requires a nonempty list");
    }
    return checkedList(value, String.class);
  }

  private static final class AppleCpusCodec implements ObjectCodec<AppleCpus> {
    @Override
    public Class<AppleCpus> getEncodedClass() {
      return AppleCpus.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, AppleCpus value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      if (!value.hasNativeImplementationForSerialization() || value.appleSplitCpu() == null) {
        throw invalid("Unsupported native Apple CPU implementation or split CPU");
      }
      c.serialize(value.appleSplitCpu(), out);
      c.serialize(cpus(value.iosMultiCpus()), out);
      c.serialize(cpus(value.visionosCpus()), out);
      c.serialize(cpus(value.watchosCpus()), out);
      c.serialize(cpus(value.tvosCpus()), out);
      c.serialize(cpus(value.macosCpus()), out);
    }

    @Override
    public AppleCpus deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      admission(c);
      String split = read(c, in, String.class);
      ImmutableList<String> ios = cpus(read(c, in, ImmutableList.class));
      ImmutableList<String> visionos = cpus(read(c, in, ImmutableList.class));
      ImmutableList<String> watchos = cpus(read(c, in, ImmutableList.class));
      ImmutableList<String> tvos = cpus(read(c, in, ImmutableList.class));
      ImmutableList<String> macos = cpus(read(c, in, ImmutableList.class));
      admission(c).reserveBytes(64);
      return AppleCpus.fromSerialization(split, ios, visionos, watchos, tvos, macos);
    }
  }
}
