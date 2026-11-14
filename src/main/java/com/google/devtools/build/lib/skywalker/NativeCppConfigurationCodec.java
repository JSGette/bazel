// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.config.CompilationMode;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.cpp.CppConfiguration;
import com.google.devtools.build.lib.rules.cpp.CppConfiguration.SerializationData;
import com.google.devtools.build.lib.rules.cpp.CppOptions;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationDependencyProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import javax.annotation.Nullable;

/**
 * All 17 materialized native C++ fragment fields in one bounded local memo.
 *
 * <p>Compose with common analysis codecs and strict options with configuration collection
 * memoization enabled, allowlisting CoreOptions and CppOptions. Restoration preserves cached
 * list/flag/path observations separately from current options, without parsing options or running
 * the native deriving constructor. The authenticated enclosing envelope binds runtime/schema;
 * temporary path validation and structural reservations are not total JVM heap accounting.
 */
public final class NativeCppConfigurationCodec implements ObjectCodec<CppConfiguration> {
  public static final String FORMAT = "strict-native-cpp-fragment-v1";

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeCppConfigurationCodec());
  }

  @Override
  public Class<CppConfiguration> getEncodedClass() {
    return CppConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext context, CppConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(context).reserveObjects(1);
    admission(context).reserveBytes(88);
    SerializationData data = value.serializationData();
    validatePaths(context, data);
    context.serialize(data.cppOptions(), out);
    context.serialize(checkedList(data.conlyopts(), String.class), out);
    context.serialize(checkedList(data.copts(), String.class), out);
    context.serialize(checkedList(data.cxxopts(), String.class), out);
    context.serialize(checkedList(data.objcopts(), String.class), out);
    context.serialize(checkedList(data.linkopts(), String.class), out);
    context.serialize(checkedList(data.ltoindexOptions(), String.class), out);
    context.serialize(checkedList(data.ltobackendOptions(), String.class), out);
    context.serialize(data.fdoPath(), out);
    context.serialize(data.fdoOptimizeLabel(), out);
    context.serialize(data.csFdoAbsolutePath(), out);
    context.serialize(data.propellerOptimizeAbsoluteCCProfile(), out);
    context.serialize(data.propellerOptimizeAbsoluteLdProfile(), out);
    out.writeUInt32NoTag(
        switch (data.compilationMode()) {
          case FASTBUILD -> 0;
          case DBG -> 1;
          case OPT -> 2;
        });
    out.writeUInt32NoTag(
        (data.stripBinaries() ? 1 : 0)
            | (data.collectCodeCoverage() ? 2 : 0)
            | (data.appleGenerateDsym() ? 4 : 0));
  }

  @Override
  public CppConfiguration deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    var options = read(context, in, CppOptions.class);
    var conly = strings(context, in);
    var copts = strings(context, in);
    var cxx = strings(context, in);
    var objc = strings(context, in);
    var link = strings(context, in);
    var ltoindex = strings(context, in);
    var ltobackend = strings(context, in);
    String fdo = nullable(context, in, String.class);
    Label fdoLabel = nullable(context, in, Label.class);
    String csFdo = nullable(context, in, String.class);
    String propellerCC = nullable(context, in, String.class);
    String propellerLD = nullable(context, in, String.class);
    CompilationMode mode =
        switch (in.readUInt32()) {
          case 0 -> CompilationMode.FASTBUILD;
          case 1 -> CompilationMode.DBG;
          case 2 -> CompilationMode.OPT;
          default -> throw invalid("Unknown native C++ compilation mode");
        };
    int flags = in.readUInt32();
    if ((flags & ~7) != 0) {
      throw invalid("Unknown native C++ configuration flags");
    }
    admission(context).reserveObjects(1);
    admission(context).reserveBytes(88);
    var data =
        new SerializationData(
            fdo,
            fdoLabel,
            csFdo,
            propellerCC,
            propellerLD,
            conly,
            copts,
            cxx,
            objc,
            link,
            ltoindex,
            ltobackend,
            options,
            (flags & 1) != 0,
            mode,
            (flags & 2) != 0,
            (flags & 4) != 0);
    validatePaths(context, data);
    admission(context).reserveBytes(88);
    return CppConfiguration.fromSerialization(data);
  }

  private static ImmutableList<String> strings(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    return checkedList(read(context, in, ImmutableList.class), String.class);
  }

  private static void validatePaths(SerializationDependencyProvider context, SerializationData data)
      throws SerializationException {
    if (data.fdoPath() != null && data.fdoOptimizeLabel() != null) {
      throw invalid("Native C++ FDO path and label are mutually exclusive");
    }
    validatePath(context, data.fdoPath());
    validatePath(context, data.csFdoAbsolutePath());
    validatePath(context, data.propellerOptimizeAbsoluteCCProfile());
    validatePath(context, data.propellerOptimizeAbsoluteLdProfile());
  }

  private static void validatePath(SerializationDependencyProvider context, @Nullable String text)
      throws SerializationException {
    if (text == null) {
      return;
    }
    if (text.length() > 65536) {
      throw invalid("Native C++ profile path exceeds bound");
    }
    admission(context).reserveObjects(1);
    admission(context).reserveBytes(32 + 2L * text.length());
    try {
      PathFragment path = PathFragment.create(text);
      if (!path.isAbsolute() || !path.getPathString().equals(text)) {
        throw invalid("Noncanonical or relative native C++ profile path");
      }
      FileSystemUtils.checkBaseName(path.getBaseName());
    } catch (IllegalArgumentException e) {
      throw new SerializationException("Invalid native C++ profile path", e);
    }
  }
}
