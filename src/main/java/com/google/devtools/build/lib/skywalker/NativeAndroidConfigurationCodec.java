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
import com.google.devtools.build.lib.rules.android.AndroidConfiguration;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ApkSigningMethod;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ConfigurationDistinguisher;
import com.google.devtools.build.lib.rules.android.AndroidConfiguration.ManifestMergerOrder;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/**
 * The 22 materialized native Android fragment fields in the enclosing bounded local memo.
 *
 * <p>Compose with the common analysis codecs and configuration-collection memoization enabled in
 * NativeBuildOptionsCodec when an enclosing value also contains Android options. Only an actually
 * shared dexopts list shares a memo occurrence. Resource-shrinking option derivation is never
 * rerun; the disabled flag, distinguisher and signing enum remain raw state. The enclosing
 * authenticated format binds this schema and runtime. This prerequisite does not enable a
 * configuration pager or claim total decoded heap accounting.
 */
public final class NativeAndroidConfigurationCodec implements ObjectCodec<AndroidConfiguration> {
  public static final String FORMAT = "strict-native-android-fragment-v1";
  private static final ConfigurationDistinguisher[] DISTINGUISHERS =
      ConfigurationDistinguisher.values();
  private static final ManifestMergerOrder[] MERGER_ORDERS = ManifestMergerOrder.values();
  private static final ApkSigningMethod[] SIGNING_METHODS = ApkSigningMethod.values();
  private static final int VALID_FLAGS = (1 << 15) - 1;

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeAndroidConfigurationCodec());
  }

  @Override
  public Class<AndroidConfiguration> getEncodedClass() {
    return AndroidConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext c, AndroidConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c);
    if (value.getClass() != AndroidConfiguration.class) {
      throw invalid("Unsupported native Android fragment implementation");
    }
    if (value.configurationDistinguisherForSerialization() == null
        || value.getManifestMergerOrder() == null
        || value.getApkSigningMethod() == null) {
      throw invalid("Null native Android fragment enum");
    }
    int flags = flags(value);
    validate(value.incrementalDexingShardsAfterProguard(), flags);
    if (value.getDexoptsSupportedInDexSharder() == null) {
      throw invalid("Null native Android dexopts");
    }
    checkedList(value.getDexoptsSupportedInDexSharder(), String.class);
    out.writeUInt32NoTag(value.configurationDistinguisherForSerialization().ordinal());
    out.writeUInt32NoTag(value.getManifestMergerOrder().ordinal());
    out.writeUInt32NoTag(value.getApkSigningMethod().ordinal());
    out.writeUInt32NoTag(value.incrementalDexingShardsAfterProguard());
    out.writeUInt32NoTag(flags);
    c.serialize(value.getDexoptsSupportedInDexSharder(), out);
    c.serialize(value.getLegacyMainDexListGenerator(), out);
    c.serialize(value.getOptimizingDexer(), out);
  }

  @Override
  public AndroidConfiguration deserialize(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    admission(c);
    ConfigurationDistinguisher distinguisher = enumValue(in, DISTINGUISHERS);
    ManifestMergerOrder merger = enumValue(in, MERGER_ORDERS);
    ApkSigningMethod signing = enumValue(in, SIGNING_METHODS);
    int shards = in.readUInt32();
    int flags = in.readUInt32();
    validate(shards, flags);
    ImmutableList<String> dexopts = checkedList(read(c, in, ImmutableList.class), String.class);
    Label mainDex = nullable(c, in, Label.class);
    Label dexer = nullable(c, in, Label.class);
    admission(c).reserveBytes(96);
    return AndroidConfiguration.fromSerialization(
        distinguisher,
        shards,
        dexopts,
        bit(flags, 0),
        bit(flags, 1),
        bit(flags, 2),
        bit(flags, 3),
        bit(flags, 4),
        bit(flags, 5),
        merger,
        signing,
        bit(flags, 6),
        bit(flags, 7),
        bit(flags, 8),
        bit(flags, 9),
        bit(flags, 10),
        bit(flags, 11),
        bit(flags, 12),
        mainDex,
        dexer,
        bit(flags, 13),
        bit(flags, 14));
  }

  private static int flags(AndroidConfiguration value) {
    return flag(value.desugarJava8(), 0)
        | flag(value.desugarJava8Libs(), 1)
        | flag(value.useAndroidResourceShrinking(), 2)
        | flag(value.useAndroidResourceCycleShrinking(), 3)
        | flag(value.useAndroidResourcePathShortening(), 4)
        | flag(value.useAndroidResourceNameObfuscation(), 5)
        | flag(value.compressJavaResources(), 6)
        | flag(value.getExportsManifestDefault(), 7)
        | flag(value.fixedResourceNeverlinking(), 8)
        | flag(value.persistentBusyboxTools(), 9)
        | flag(value.persistentMultiplexBusyboxTools(), 10)
        | flag(value.persistentDexDesugar(), 11)
        | flag(value.persistentMultiplexDexDesugar(), 12)
        | flag(value.getJavaResourcesFromOptimizedJar(), 13)
        | flag(value.disableAndroidFragmentForSerialization(), 14);
  }

  private static int flag(boolean value, int index) {
    return value ? 1 << index : 0;
  }

  private static boolean bit(int flags, int index) {
    return (flags & (1 << index)) != 0;
  }

  private static void validate(int shards, int flags) throws SerializationException {
    if (shards < 0 || (flags & ~VALID_FLAGS) != 0 || (bit(flags, 1) && !bit(flags, 0))) {
      throw invalid("Invalid native Android fragment scalar state");
    }
  }

  private static <T> T enumValue(CodedInputStream in, T[] values)
      throws IOException, SerializationException {
    int ordinal = in.readUInt32();
    if (ordinal < 0 || ordinal >= values.length) {
      throw invalid("Unknown native Android fragment enum");
    }
    return values[ordinal];
  }
}
