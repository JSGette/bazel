// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Ordering;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.CommandLineLimits;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.config.FeatureSet;
import com.google.devtools.build.lib.analysis.config.OutputDirectories;
import com.google.devtools.build.lib.analysis.config.OutputDirectories.SerializationData;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.util.Comparator;
import java.util.Objects;

/**
 * Materialized directory, command-line limit and feature snapshots for a configuration envelope.
 *
 * <p>Compose with common analysis and action-environment codecs (including its natural String set
 * codec). The enclosing authenticated envelope must bind this exact BlazeDirectories runtime and
 * filesystem, OS and implementation identity. No directory lookup, option parsing, global interning
 * or reconstruction from current options occurs here. These finite structural admissions are not
 * measured total JVM heap or a full BuildConfigurationValue codec.
 */
public final class NativeConfigurationAuxiliaryCodecs {
  public static final String FORMAT = "strict-native-configuration-auxiliary-v1";

  private NativeConfigurationAuxiliaryCodecs() {}

  public static void registerWith(
      ObjectCodecRegistry.Builder registry, BlazeDirectories directories) {
    registry.add(new DirectoriesCodec(Objects.requireNonNull(directories)));
    registry.add(new LimitsCodec());
    registry.add(new FeaturesCodec());
    registry.addReferenceConstant(CommandLineLimits.UNLIMITED);
    registry.addReferenceConstant(FeatureSet.EMPTY);
  }

  private record DirectoriesCodec(BlazeDirectories directories)
      implements ObjectCodec<OutputDirectories> {
    @Override
    public Class<OutputDirectories> getEncodedClass() {
      return OutputDirectories.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, OutputDirectories value, CodedOutputStream out)
        throws SerializationException, IOException {
      if (value.getClass() != OutputDirectories.class) {
        throw invalid("Unsupported output directories subclass");
      }
      admission(context).reserveObjects(1);
      admission(context).reserveBytes(48);
      SerializationData data = value.serializationData();
      if (data.directories() != directories) {
        throw invalid("Output directories belong to a different runtime");
      }
      context.serialize(data.mnemonic(), out);
      context.serialize(data.outputDirectory(), out);
      context.serialize(data.binDirectory(), out);
      context.serialize(data.genfilesDirectory(), out);
      context.serialize(data.testlogsDirectory(), out);
      out.writeUInt32NoTag(data.mergeGenfilesDirectory() ? 1 : 0);
    }

    @Override
    public OutputDirectories deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      String mnemonic = read(context, in, String.class);
      ArtifactRoot output = read(context, in, ArtifactRoot.class);
      ArtifactRoot bin = read(context, in, ArtifactRoot.class);
      ArtifactRoot genfiles = read(context, in, ArtifactRoot.class);
      ArtifactRoot testlogs = read(context, in, ArtifactRoot.class);
      int merge = in.readUInt32();
      if (merge > 1 || merge < 0) {
        throw invalid("Unknown native directory merge flag");
      }
      admission(context).reserveObjects(1);
      admission(context).reserveBytes(96);
      return OutputDirectories.fromSerialization(
          new SerializationData(
              directories, mnemonic, output, bin, genfiles, testlogs, merge == 1));
    }
  }

  private static final class LimitsCodec implements ObjectCodec<CommandLineLimits> {
    @Override
    public Class<CommandLineLimits> getEncodedClass() {
      return CommandLineLimits.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(
        SerializationContext context, CommandLineLimits value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(context);
      if (value.getClass() != CommandLineLimits.class) {
        throw invalid("Unsupported command line limits subclass");
      }
      out.writeSInt32NoTag(value.maxLength);
    }

    @Override
    public CommandLineLimits deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      admission(context).reserveBytes(24);
      return new CommandLineLimits(in.readSInt32());
    }
  }

  private static final class FeaturesCodec implements ObjectCodec<FeatureSet> {
    @Override
    public Class<FeatureSet> getEncodedClass() {
      return FeatureSet.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext context, FeatureSet value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(context);
      validateFeatures(value.on(), value.off());
      context.serialize(value.on(), out);
      context.serialize(value.off(), out);
    }

    @Override
    public FeatureSet deserialize(DeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      ImmutableSet<String> on = strings(read(context, in, ImmutableSet.class));
      ImmutableSet<String> off = strings(read(context, in, ImmutableSet.class));
      validateFeatures(on, off);
      admission(context).reserveBytes(32);
      return new FeatureSet(on, off);
    }
  }

  private static void validateFeatures(ImmutableSet<?> on, ImmutableSet<?> off)
      throws SerializationException {
    strings(on);
    strings(off);
    for (Object feature : on) {
      if (off.contains(feature)) {
        throw invalid("Native feature on/off sets overlap");
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static ImmutableSet<String> strings(ImmutableSet<?> value) throws SerializationException {
    if (value.size() > 65536) {
      throw invalid("Native feature set exceeds bound");
    }
    if (value instanceof ImmutableSortedSet<?> sorted
        && !sorted.comparator().equals(Ordering.natural())
        && !sorted.comparator().equals(Comparator.naturalOrder())) {
      throw invalid("Unsupported native feature ordering");
    }
    for (Object item : value) {
      if (!(item instanceof String)) {
        throw invalid("Native feature set requires strings");
      }
    }
    return (ImmutableSet<String>) value;
  }
}
