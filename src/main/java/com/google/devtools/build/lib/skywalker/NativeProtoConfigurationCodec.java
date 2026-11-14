// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.rules.proto.ProtoConfiguration;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * Exact native proto fragment fields in the enclosing bounded local memo.
 *
 * <p>Compose with the common analysis codecs and a NativeBuildOptionsCodec with configuration
 * collection memoization enabled. The options allowlist must include ProtoConfiguration.Options.
 * Each materialized list remains independent of its options field unless the native objects
 * actually share that occurrence. No fragment constructor, option-based derivation or list copying
 * is used during restoration. The enclosing authenticated format binds this schema and runtime.
 * This prerequisite does not construct a BuildConfigurationValue or claim total heap accounting.
 */
public final class NativeProtoConfigurationCodec implements ObjectCodec<ProtoConfiguration> {
  public static final String FORMAT = "strict-native-proto-fragment-v1";

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeProtoConfigurationCodec());
  }

  @Override
  public Class<ProtoConfiguration> getEncodedClass() {
    return ProtoConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext context, ProtoConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context);
    if (value.getClass() != ProtoConfiguration.class) {
      throw invalid("Unsupported native proto fragment implementation");
    }
    context.serialize(value.optionsForSerialization(), out);
    context.serialize(strings(value.protocOptsForSerialization()), out);
    context.serialize(strings(value.ccProtoLibraryHeaderSuffixesForStarlark()), out);
    context.serialize(strings(value.ccProtoLibrarySourceSuffixesForStarlark()), out);
  }

  @Override
  public ProtoConfiguration deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    var options = read(context, in, ProtoConfiguration.Options.class);
    var protoc = checkedList(read(context, in, ImmutableList.class), String.class);
    var headers = checkedList(read(context, in, ImmutableList.class), String.class);
    var sources = checkedList(read(context, in, ImmutableList.class), String.class);
    admission(context).reserveBytes(32);
    return ProtoConfiguration.fromSerialization(options, protoc, headers, sources);
  }

  private static ImmutableList<String> strings(List<String> values) throws SerializationException {
    if (!(values instanceof ImmutableList<?> immutable)) {
      throw invalid("Unsupported mutable proto fragment list");
    }
    return checkedList(immutable, String.class);
  }
}
