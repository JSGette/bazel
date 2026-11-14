// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.PlatformConfiguration;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.util.RegexFilter;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/**
 * Five observed native platform fields, using the enclosing bounded operation memo.
 *
 * <p>Compose with common analysis codecs and NativeBuildOptionsCodec with collection memoization
 * enabled. Its single exact RegexFilter codec also serves options and per-label option fields.
 * Native target-platform selection and list copying are not rerun. The enclosing authenticated
 * format binds schema/runtime; native Label canonicalization remains in force. This prerequisite
 * does not construct a partial BuildConfigurationValue or claim total heap/regex-engine accounting.
 */
public final class NativePlatformConfigurationCodec implements ObjectCodec<PlatformConfiguration> {
  public static final String FORMAT = "strict-native-platform-fragment-v1";

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativePlatformConfigurationCodec());
  }

  @Override
  public Class<PlatformConfiguration> getEncodedClass() {
    return PlatformConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext context, PlatformConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context);
    if (value.getClass() != PlatformConfiguration.class) {
      throw invalid("Unsupported native platform fragment implementation");
    }
    if (value.getHostPlatform() == null
        || value.getTargetPlatform() == null
        || value.toolchainResolutionDebugFilterForSerialization() == null) {
      throw invalid("Unsupported null native platform field");
    }
    context.serialize(value.getHostPlatform(), out);
    context.serialize(checkedList(value.getExtraExecutionPlatforms(), String.class), out);
    context.serialize(value.getTargetPlatform(), out);
    context.serialize(checkedList(value.getExtraToolchains(), String.class), out);
    context.serialize(value.toolchainResolutionDebugFilterForSerialization(), out);
  }

  @Override
  public PlatformConfiguration deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    Label host = read(context, in, Label.class);
    ImmutableList<String> execution =
        checkedList(read(context, in, ImmutableList.class), String.class);
    Label target = read(context, in, Label.class);
    ImmutableList<String> toolchains =
        checkedList(read(context, in, ImmutableList.class), String.class);
    RegexFilter filter = read(context, in, RegexFilter.class);
    admission(context).reserveBytes(40);
    return PlatformConfiguration.fromSerialization(host, execution, target, toolchains, filter);
  }
}
