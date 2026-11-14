// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.analysis.config.BuildOptionDetails;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.util.Objects;

/** Recorded native option values, never rebuilt from the configuration's current options. */
public final class NativeBuildOptionDetailsCodec implements ObjectCodec<BuildOptionDetails> {
  private final NativeBuildOptionsCodec options;

  public NativeBuildOptionDetailsCodec(NativeBuildOptionsCodec options) {
    this.options = Objects.requireNonNull(options);
    if (!options.supportsSnapshotValues()) {
      throw new IllegalArgumentException("Option details require the raw snapshot schema");
    }
  }

  @Override
  public Class<BuildOptionDetails> getEncodedClass() {
    return BuildOptionDetails.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(
      SerializationContext context, BuildOptionDetails value, CodedOutputStream out)
      throws SerializationException, IOException {
    try {
      options.writeDetails(context, value, out);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid native option snapshot", e);
    }
  }

  @Override
  public BuildOptionDetails deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    try {
      return options.readDetails(context, in);
    } catch (RuntimeException e) {
      throw new SerializationException("Invalid native option snapshot record", e);
    }
  }
}
