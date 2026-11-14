// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.admission;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedList;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.checkedNestedSet;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.invalid;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.nullable;
import static com.google.devtools.build.lib.skywalker.NativeAnalysisObjectCodecs.read;

import com.google.common.base.Optional;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptionConverters.StrictDepsMode;
import com.google.devtools.build.lib.analysis.config.FragmentFactory.FragmentKey;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.rules.java.JavaConfiguration;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.JavaClasspathMode;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.NamedLabel;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.OneVersionEnforcementLevel;
import com.google.devtools.build.lib.rules.java.JavaConfiguration.SerializationData;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/**
 * All 27 stored native Java fields, with finite NamedLabel and Java FragmentKey ownership.
 *
 * <p>Compose with the common analysis codecs and strict options with configuration-collection
 * memoization enabled. Native string/label lists and the javac nested-set DAG use that same memo;
 * no javac tokenization, option derivation, graph lookup or reflective class loading occurs here.
 * Only the exact JavaConfiguration FragmentKey class tag is accepted. Guava Optional is admitted
 * only for Label/absent and preserves the wrapper occurrence inside NamedLabel. The authenticated
 * enclosing envelope binds runtime/schema. Structural reservations do not certify total JVM heap or
 * construct a partial BuildConfigurationValue.
 */
public final class NativeJavaConfigurationCodec implements ObjectCodec<JavaConfiguration> {
  public static final String FORMAT = "strict-native-java-fragment-v1";
  private static final OneVersionEnforcementLevel[] ONE_VERSION =
      OneVersionEnforcementLevel.values();
  private static final JavaClasspathMode[] CLASSPATH = JavaClasspathMode.values();
  private static final StrictDepsMode[] STRICT_DEPS = StrictDepsMode.values();
  private static final int VALID_FLAGS = (1 << 14) - 1;

  public static void registerWith(ObjectCodecRegistry.Builder registry) {
    registry.add(new NativeJavaConfigurationCodec());
    registry.add(new NamedLabelCodec());
    registry.add(new LabelOptionalCodec());
    registry.add(new JavaFragmentKeyCodec());
  }

  @Override
  public Class<JavaConfiguration> getEncodedClass() {
    return JavaConfiguration.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext c, JavaConfiguration value, CodedOutputStream out)
      throws SerializationException, IOException {
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(144);
    SerializationData data = value.serializationData();
    validate(
        data.generateJavaDeps(),
        data.javaClasspath(),
        data.runLocalJavaOptimizations(),
        data.bytecodeOptimizer());
    c.serialize(data.commandLineJavacFlags(), out);
    checkedNestedSet(c, data.commandLineJavacFlags(), String.class);
    c.serialize(data.javaLauncherLabel(), out);
    c.serialize(checkedList(data.defaultJvmFlags(), String.class), out);
    c.serialize(data.fixDepsTool(), out);
    c.serialize(data.proguardBinary(), out);
    c.serialize(data.bytecodeOptimizer(), out);
    c.serialize(data.localJavaOptimizationConfiguration(), out);
    c.serialize(checkedList(data.pluginList(), Label.class), out);
    out.writeUInt32NoTag(data.enforceOneVersion().ordinal());
    out.writeUInt32NoTag(data.javaClasspath().ordinal());
    out.writeUInt32NoTag(data.strictJavaDeps().ordinal());
    out.writeSInt32NoTag(data.bytecodeOptimizationPassActions());
    out.writeSInt32NoTag(data.experimentalTurbineCpuReservation());
    out.writeUInt32NoTag(flags(data));
  }

  @Override
  public JavaConfiguration deserialize(DeserializationContext c, CodedInputStream in)
      throws SerializationException, IOException {
    admission(c);
    NestedSet<String> javac = checkedNestedSet(c, read(c, in, NestedSet.class), String.class);
    Label launcher = nullable(c, in, Label.class);
    ImmutableList<String> jvm = checkedList(read(c, in, ImmutableList.class), String.class);
    String fix = nullable(c, in, String.class);
    Label proguard = nullable(c, in, Label.class);
    NamedLabel optimizer = read(c, in, NamedLabel.class);
    Label localConfig = nullable(c, in, Label.class);
    ImmutableList<Label> plugins = checkedList(read(c, in, ImmutableList.class), Label.class);
    OneVersionEnforcementLevel oneVersion = enumValue(in, ONE_VERSION);
    JavaClasspathMode classpath = enumValue(in, CLASSPATH);
    StrictDepsMode strict = enumValue(in, STRICT_DEPS);
    int passes = in.readSInt32();
    int cpu = in.readSInt32();
    int flags = in.readUInt32();
    if ((flags & ~VALID_FLAGS) != 0) {
      throw invalid("Unknown native Java fragment flags");
    }
    validate(bit(flags, 2), classpath, bit(flags, 5), optimizer);
    admission(c).reserveObjects(1);
    admission(c).reserveBytes(288); // Temporary exact-state record and native fragment.
    return JavaConfiguration.fromSerialization(
        new SerializationData(
            javac,
            launcher,
            bit(flags, 0),
            bit(flags, 1),
            bit(flags, 2),
            oneVersion,
            bit(flags, 3),
            classpath,
            bit(flags, 4),
            jvm,
            strict,
            fix,
            proguard,
            optimizer,
            bit(flags, 5),
            localConfig,
            bit(flags, 6),
            passes,
            bit(flags, 7),
            bit(flags, 8),
            bit(flags, 9),
            plugins,
            bit(flags, 10),
            cpu,
            bit(flags, 11),
            bit(flags, 12),
            bit(flags, 13)));
  }

  private static void validate(
      boolean generateDeps,
      JavaClasspathMode classpath,
      boolean localOptimizations,
      NamedLabel optimizer)
      throws SerializationException {
    if ((!generateDeps && classpath != JavaClasspathMode.OFF)
        || (!optimizer.label().isPresent()
            && (!optimizer.name().equals("Proguard") || localOptimizations))) {
      throw invalid("Inconsistent materialized native Java optimizer/dependency state");
    }
  }

  private static int flags(SerializationData data) {
    return flag(data.useIjars(), 0)
        | flag(data.useHeaderCompilation(), 1)
        | flag(data.generateJavaDeps(), 2)
        | flag(data.enforceOneVersionOnJavaTests(), 3)
        | flag(data.inmemoryJdepsFiles(), 4)
        | flag(data.runLocalJavaOptimizations(), 5)
        | flag(data.splitBytecodeOptimizationPass(), 6)
        | flag(data.enforceProguardFileExtension(), 7)
        | flag(data.runAndroidLint(), 8)
        | flag(data.explicitJavaTestDeps(), 9)
        | flag(data.experimentalTurbineAnnotationProcessing(), 10)
        | flag(data.experimentalTurbineOutputRootRelativePath(), 11)
        | flag(data.experimentalEnableJspecify(), 12)
        | flag(data.disallowJavaImportExports(), 13);
  }

  private static int flag(boolean value, int index) {
    return value ? 1 << index : 0;
  }

  private static boolean bit(int flags, int index) {
    return (flags & (1 << index)) != 0;
  }

  private static <T> T enumValue(CodedInputStream in, T[] values)
      throws IOException, SerializationException {
    int ordinal = in.readUInt32();
    if (ordinal < 0 || ordinal >= values.length) {
      throw invalid("Unknown native Java fragment enum");
    }
    return values[ordinal];
  }

  private static final class NamedLabelCodec implements ObjectCodec<NamedLabel> {
    @Override
    public Class<NamedLabel> getEncodedClass() {
      return NamedLabel.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, NamedLabel value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      c.serialize(value.name(), out);
      c.serialize(value.label(), out);
    }

    @Override
    public NamedLabel deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      String name = read(c, in, String.class);
      Optional<Label> label = labelOptional(read(c, in, Optional.class));
      admission(c).reserveBytes(32);
      return NamedLabel.create(name, label);
    }
  }

  @SuppressWarnings("unchecked")
  private static Optional<Label> labelOptional(Optional<?> value) throws SerializationException {
    if (value.isPresent() && !(value.get() instanceof Label)) {
      throw invalid("Only native Label/absent Optional is supported");
    }
    return (Optional<Label>) value;
  }

  @SuppressWarnings("rawtypes")
  private static final class LabelOptionalCodec implements ObjectCodec<Optional> {
    private static final Class<?> ABSENT = Optional.absent().getClass();
    private static final Class<?> PRESENT = Optional.of(Boolean.TRUE).getClass();

    @Override
    public Class<Optional> getEncodedClass() {
      return Optional.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, Optional value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      if (value.getClass() != ABSENT && value.getClass() != PRESENT) {
        throw invalid("Unsupported native Label Optional implementation");
      }
      c.serialize(labelOptional(value).orNull(), out);
    }

    @Override
    public Optional deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      Label value = nullable(c, in, Label.class);
      admission(c).reserveBytes(24);
      return Optional.fromNullable(value);
    }
  }

  private static final class JavaFragmentKeyCodec implements ObjectCodec<FragmentKey> {
    @Override
    public Class<FragmentKey> getEncodedClass() {
      return FragmentKey.class;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public void serialize(SerializationContext c, FragmentKey value, CodedOutputStream out)
        throws SerializationException, IOException {
      admission(c);
      if (value.fragmentClass() != JavaConfiguration.class) {
        throw invalid("Unsupported non-Java native fragment owner");
      }
      out.writeUInt32NoTag(0);
      c.serialize(value.buildOptions(), out);
    }

    @Override
    public FragmentKey deserialize(DeserializationContext c, CodedInputStream in)
        throws SerializationException, IOException {
      if (in.readUInt32() != 0) {
        throw invalid("Unknown native Java fragment owner class tag");
      }
      BuildOptions options = read(c, in, BuildOptions.class);
      admission(c).reserveBytes(32);
      return new FragmentKey(options, JavaConfiguration.class);
    }
  }
}
