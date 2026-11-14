// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.packages;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.packages.PackageCodecDependencies.SimplePackageCodecDependencies;
import com.google.devtools.build.lib.packages.util.PackageLoadingTestCase;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.testing.junit.testparameterinjector.TestParameter;
import com.google.testing.junit.testparameterinjector.TestParameterInjector;
import java.io.IOException;
import net.starlark.java.eval.Module;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Targeted invalid native bodies, not an adversarial AutoRegistry parser or decoded-heap proof. */
@RunWith(TestParameterInjector.class)
public final class NativePackageSerializerMalformedBodyTest extends PackageLoadingTestCase {
  private static final String IDENTITY = "native-package-malformed-body-test";

  private enum Mutation {
    BOOLEAN_TYPE("stored attribute type mismatch"),
    LIST_ELEMENT_TYPE("stored attribute type mismatch"),
    OUTPUT_LIST("captured outputs differ from frozen outs"),
    TARGET_NAME("invalid target name"),
    BUILD_LABEL("BUILD metadata label mismatch"),
    SOURCE_ROOT("BUILD metadata source root mismatch");
    final String reason;

    Mutation(String reason) {
      this.reason = reason;
    }
  }

  @Test
  public void malformedNativeBodyIsRejected(@TestParameter Mutation mutation) throws Exception {
    scratch.file(
        "pkg/BUILD",
        "genrule(name='generate', srcs=[], outs=['out'], cmd='true', local=True, tags=['valid'])");
    Package original = getTarget("//pkg:generate").getPackage();
    var strict = new NativePackageSerializer(ruleClassProvider, IDENTITY);
    assertThat(strict.unsupportedReason(original)).isNull();
    var malformed =
        codecs(new MutatingSerializer(mutation)).serializeMemoized(new PackageValue(original));
    scratch.overwriteFile("pkg/BUILD", "fail('malformed decoding must not evaluate BUILD')");
    assertThat(
            assertThrows(
                SerializationException.class, () -> codecs(strict).deserializeMemoized(malformed)))
        .hasMessageThat()
        .contains(mutation.reason);
    assertThat(original.getTarget("out").getPackage()).isSameInstanceAs(original);
  }

  @Test
  public void directLoadPreflightDoesNotTraverseModuleContext() {
    // Without a BazelModuleContext, trying to traverse this module's load graph would fail.
    var declarations =
        new Package.Declarations.Builder()
            .setDirectLoads(ImmutableList.of(Module.create()))
            .build();
    assertThat(declarations.hasNoStarlarkLoadsForNativeSerialization()).isFalse();
    var empty = new Package.Declarations.Builder().setDirectLoads(ImmutableList.of()).build();
    assertThat(empty.hasNoStarlarkLoadsForNativeSerialization()).isTrue();
    var precomputed =
        new Package.Declarations.Builder().setTransitiveLoads(ImmutableList.of()).build();
    assertThat(precomputed.hasNoStarlarkLoadsForNativeSerialization()).isTrue();
  }

  private ObjectCodecs codecs(PackageSerializerInterface serializer) {
    return new ObjectCodecs(
        AutoRegistry.get().getBuilder().addReferenceConstant(fileSystem).build(),
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, fileSystem)
            .put(RootCodecDependencies.class, new RootCodecDependencies())
            .put(PackageCodecDependencies.class, new SimplePackageCodecDependencies(serializer))
            .build());
  }

  /** Writes native format2 from real frozen fields while changing exactly one wire value. */
  private static final class MutatingSerializer implements PackageSerializerInterface {
    private final Mutation mutation;

    MutatingSerializer(Mutation mutation) {
      this.mutation = mutation;
    }

    @Override
    public void serialize(SerializationContext context, Package pkg, CodedOutputStream out)
        throws SerializationException, IOException {
      out.writeInt32NoTag(2);
      out.writeStringNoTag(IDENTITY);
      context.serialize(metadata(pkg.getMetadata()), out);
      writeArgs(context, pkg.getPackageArgs(), out);
      context.serialize(pkg.getMakeEnvironment(), out);
      out.writeInt64NoTag(pkg.getComputationSteps());
      out.writeInt64NoTag(pkg.getPackageOverhead().orElse(-1));
      out.writeBoolNoTag(pkg.hasFullMacroInformationForSerialization());
      out.writeInt32NoTag(pkg.getTargets().size());
      var rules =
          pkg.getTargets().stream().filter(Rule.class::isInstance).map(Rule.class::cast).toList();
      out.writeInt32NoTag(rules.size());
      for (Rule rule : rules) {
        context.serialize(rule.getLabel(), out);
        context.serialize(rule.getLocation(), out);
        out.writeStringNoTag(rule.getRuleClass());
        AttributeProvider provider = rule.getAttributeProvider();
        out.writeInt32NoTag(provider.getAttributeCount());
        for (int i = 0; i < provider.getAttributeCount(); i++) {
          out.writeStringNoTag(provider.getAttribute(i).getName());
          out.writeStringNoTag(provider.getAttribute(i).getType().toString());
        }
        var attrs = rule.snapshotFrozenAttributes();
        out.writeInt32NoTag(attrs.indices().length);
        boolean changed = false;
        for (int i = 0; i < attrs.indices().length; i++) {
          int index = attrs.indices()[i];
          out.writeInt32NoTag(index);
          Object value = attrs.values()[i];
          String name = provider.getAttribute(index).getName();
          if (mutation == Mutation.BOOLEAN_TYPE && name.equals("local")) {
            value = "not-a-boolean";
            changed = true;
          } else if (mutation == Mutation.LIST_ELEMENT_TYPE && name.equals("tags")) {
            value = ImmutableList.of(rule.getLabel());
            changed = true;
          }
          context.serialize(value, out);
        }
        if (mutation == Mutation.BOOLEAN_TYPE || mutation == Mutation.LIST_ELEMENT_TYPE) {
          assertThat(changed).isTrue();
        }
        out.writeInt32NoTag(attrs.explicitWords().length);
        for (long word : attrs.explicitWords()) {
          out.writeFixed64NoTag(word);
        }
        out.writeInt32NoTag(rule.getOutputFiles().size());
        for (OutputFile output : rule.getOutputFiles()) {
          Label label = output.getLabel();
          if (mutation == Mutation.OUTPUT_LIST) {
            label = Label.createUnvalidated(pkg.getPackageIdentifier(), "other.out");
          } else if (mutation == Mutation.TARGET_NAME) {
            label = Label.createUnvalidated(pkg.getPackageIdentifier(), "../invalid");
          }
          context.serialize(label, out);
          out.writeStringNoTag(output.getOutputKey());
        }
      }
      var inputs =
          pkg.getTargets().stream()
              .filter(InputFile.class::isInstance)
              .map(InputFile.class::cast)
              .toList();
      out.writeInt32NoTag(inputs.size());
      for (InputFile input : inputs) {
        assertThat(input.getClass()).isEqualTo(InputFile.class);
        out.writeInt32NoTag(0);
        context.serialize(input.getLabel(), out);
        context.serialize(input.getLocation(), out);
      }
    }

    @SuppressWarnings("deprecation")
    private Package.Metadata metadata(Package.Metadata metadata) {
      if (mutation != Mutation.BUILD_LABEL && mutation != Mutation.SOURCE_ROOT) {
        return metadata;
      }
      return new Package.Metadata(
          metadata.packageIdentifier(),
          metadata.buildFilename(),
          mutation == Mutation.BUILD_LABEL
              ? Label.createUnvalidated(metadata.packageIdentifier(), "NOT_BUILD")
              : metadata.buildFileLabel(),
          metadata.workspaceName(),
          metadata.repositoryMapping(),
          metadata.associatedModuleName(),
          metadata.associatedModuleVersion(),
          metadata.configSettingVisibilityPolicy(),
          metadata.succinctTargetNotFoundErrors(),
          mutation == Mutation.SOURCE_ROOT
              ? Root.fromPath(metadata.sourceRoot().asPath().getRelative("wrong-root"))
              : metadata.sourceRoot());
    }

    private static void writeArgs(
        SerializationContext context, PackageArgs args, CodedOutputStream out)
        throws SerializationException, IOException {
      context.serialize(args.defaultVisibility(), out);
      context.serialize(args.defaultTestOnly(), out);
      context.serialize(args.defaultDeprecation(), out);
      context.serialize(args.features(), out);
      out.writeBoolNoTag(args.license() != null);
      context.serialize(args.defaultCompatibleWith(), out);
      context.serialize(args.defaultRestrictedTo(), out);
      context.serialize(args.defaultPackageMetadata(), out);
      context.serialize(args.transitiveVisibility(), out);
      context.serialize(args.defaultHdrsCheck(), out);
    }

    @Override
    public Package deserialize(DeserializationContext context, CodedInputStream in) {
      throw new AssertionError("Only the real strict serializer may decode the mutated body");
    }
  }
}
