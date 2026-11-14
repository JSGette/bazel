// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.analysis.ShellConfiguration;
import com.google.devtools.build.lib.analysis.test.CoverageConfiguration;
import com.google.devtools.build.lib.analysis.test.CoverageConfiguration.CoverageOptions;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits.Admission;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/**
 * Materialized Shell/Coverage fragments with their exact nullable path/options memo references.
 *
 * <p>Compose with {@link NativeBuildOptionsCodec#registerWith} in one finite bounded registry;
 * CoverageOptions must be in its allowlist. No environment finder, process-global defaults,
 * replacement options or partial BuildConfigurationValue participate in reconstruction. The
 * enclosing authenticated format binds this schema/runtime and native shell fallback globals.
 * Declared allocation admission is not total JVM heap accounting.
 */
public final class NativeShellAndCoverageFragmentCodecs {
  public static final String FORMAT = "strict-native-shell-coverage-fragments-v1";

  private NativeShellAndCoverageFragmentCodecs() {}

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new ShellCodec());
    registry.add(new CoverageCodec());
  }

  private static final class ShellCodec implements ObjectCodec<ShellConfiguration> {
    @Override
    public Class<ShellConfiguration> getEncodedClass() {
      return ShellConfiguration.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, ShellConfiguration value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(context);
      if (value.getClass() != ShellConfiguration.class) {
        throw invalid("Unsupported native shell fragment implementation");
      }
      context.serialize(value.defaultShellExecutableForSerialization(), out);
    }

    @Override
    public ShellConfiguration deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = admission(context);
      Object value = context.deserialize(in);
      if (value != null && !(value instanceof PathFragment)) {
        throw invalid("Expected nullable native shell path");
      }
      admission.reserveBytes(24);
      return ShellConfiguration.fromSerialization((PathFragment) value);
    }
  }

  private static final class CoverageCodec implements ObjectCodec<CoverageConfiguration> {
    @Override
    public Class<CoverageConfiguration> getEncodedClass() {
      return CoverageConfiguration.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, CoverageConfiguration value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(context);
      if (value.getClass() != CoverageConfiguration.class) {
        throw invalid("Unsupported native coverage fragment implementation");
      }
      context.serialize(value.optionsForSerialization(), out);
    }

    @Override
    public CoverageConfiguration deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      Admission admission = admission(context);
      Object value = context.deserialize(in);
      if (value != null && !(value instanceof CoverageOptions)) {
        throw invalid("Expected nullable native coverage options");
      }
      admission.reserveBytes(24);
      return CoverageConfiguration.fromSerialization((CoverageOptions) value);
    }
  }

  private static Admission admission(SerializationDependencyProvider context)
      throws SerializationException {
    try {
      Admission result = context.getDependency(Admission.class);
      if (result != null) {
        return result;
      }
    } catch (NullPointerException e) {
      throw new SerializationException("Native fragment codec requires bounded admission", e);
    }
    throw invalid("Native fragment codec requires bounded admission");
  }

  private static SerializationException invalid(String message) {
    return new SerializationException(message);
  }
}
