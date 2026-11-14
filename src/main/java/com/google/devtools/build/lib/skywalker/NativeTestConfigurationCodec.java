// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.analysis.test.TestConfiguration;
import com.google.devtools.build.lib.analysis.test.TestConfiguration.TestOptions;
import com.google.devtools.build.lib.packages.TestSize;
import com.google.devtools.build.lib.packages.TestTimeout;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.SortedMap;

/**
 * The four materialized native test-fragment fields in the enclosing bounded local memo.
 *
 * <p>The registry must supply strict native TestOptions and finite immutable-map codecs. Options,
 * timeout and resource-map aliases share that memo; native option constructors and normalization
 * never reconstruct the fragment. The enclosing authenticated persistence envelope binds schema and
 * runtime identity. This prerequisite does not enable a configuration pager or account all decoded
 * JVM heap; reservations cover declared structure.
 */
public final class NativeTestConfigurationCodec implements ObjectCodec<TestConfiguration> {
  public static final String FORMAT = "strict-native-test-configuration-v1";
  private static final int MAX_RESOURCES = 65536;

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeTestConfigurationCodec());
  }

  @Override
  public Class<TestConfiguration> getEncodedClass() {
    return TestConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext context, TestConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context);
    if (value.getClass() != TestConfiguration.class) {
      throw invalid("Unsupported native test configuration implementation");
    }
    TestOptions options = value.optionsForSerialization();
    ImmutableMap<TestTimeout, Duration> timeouts = timeouts(value.getTestTimeout());
    ImmutableMap<TestSize, ImmutableMap<String, Double>> resources =
        resources(value.testResourcesForSerialization());
    validateState(options, timeouts, value.shouldInclude(), resources);
    context.serialize(options, out);
    context.serialize(timeouts, out);
    out.writeBoolNoTag(value.shouldInclude());
    context.serialize(resources, out);
  }

  @Override
  public TestConfiguration deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    Admission admission = admission(context);
    Object decodedOptions = context.deserialize(in);
    if (decodedOptions != null && !(decodedOptions instanceof TestOptions)) {
      throw invalid("Native test fragment requires its exact TestOptions field");
    }
    TestOptions options = (TestOptions) decodedOptions;
    ImmutableMap<TestTimeout, Duration> timeouts = timeouts(context.deserialize(in));
    int include = in.readRawByte() & 255;
    if (include > 1) {
      throw invalid("Noncanonical native test configuration boolean");
    }
    ImmutableMap<TestSize, ImmutableMap<String, Double>> resources =
        resources(context.deserialize(in));
    validateState(options, timeouts, include != 0, resources);
    admission.reserveBytes(40);
    return TestConfiguration.fromSerialization(options, timeouts, include != 0, resources);
  }

  private static void validateState(
      TestOptions options,
      ImmutableMap<TestTimeout, Duration> timeouts,
      boolean include,
      ImmutableMap<TestSize, ImmutableMap<String, Double>> resources)
      throws SerializationException {
    if (options == null) {
      if (include || timeouts != null || !resources.isEmpty()) {
        throw invalid("Inconsistent excluded native test configuration");
      }
    } else if (!include || timeouts == null) {
      throw invalid("Inconsistent included native test configuration");
    }
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<TestTimeout, Duration> timeouts(Object value)
      throws SerializationException {
    if (value == null) {
      return null;
    }
    if (!(value instanceof ImmutableMap<?, ?> map)
        || value instanceof SortedMap<?, ?>
        || map.size() > 4) {
      throw invalid("Unsupported materialized test timeout map");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof TestTimeout) || !(entry.getValue() instanceof Duration)) {
        throw invalid("Invalid materialized test timeout entry");
      }
    }
    return (ImmutableMap<TestTimeout, Duration>) map;
  }

  @SuppressWarnings("unchecked")
  private static ImmutableMap<TestSize, ImmutableMap<String, Double>> resources(Object value)
      throws SerializationException {
    if (!(value instanceof ImmutableMap<?, ?> map)
        || value instanceof SortedMap<?, ?>
        || map.size() > 4) {
      throw invalid("Unsupported materialized test resource map");
    }
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof TestSize)
          || !(entry.getValue() instanceof ImmutableMap<?, ?> amounts)
          || amounts instanceof SortedMap<?, ?>
          || amounts.size() > MAX_RESOURCES) {
        throw invalid("Invalid materialized test resource group");
      }
      for (var amount : amounts.entrySet()) {
        if (!(amount.getKey() instanceof String) || !(amount.getValue() instanceof Double)) {
          throw invalid("Invalid materialized test resource amount");
        }
      }
    }
    return (ImmutableMap<TestSize, ImmutableMap<String, Double>>) map;
  }

  private static Admission admission(SerializationDependencyProvider context)
      throws SerializationException {
    try {
      return context.getDependency(Admission.class);
    } catch (NullPointerException e) {
      throw new SerializationException("Native test configuration requires bounded admission", e);
    }
  }

  private static SerializationException invalid(String message) {
    return new SerializationException(message);
  }
}
