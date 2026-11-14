// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.TargetParsingException;
import com.google.devtools.build.lib.packages.InputFile;
import com.google.devtools.build.lib.packages.NativePackageSerializer;
import com.google.devtools.build.lib.packages.OutputFile;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.PackageCodecDependencies;
import com.google.devtools.build.lib.packages.PackageCodecDependencies.SimplePackageCodecDependencies;
import com.google.devtools.build.lib.packages.Rule;
import com.google.devtools.build.lib.packages.Target;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.serialization.AutoRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skywalker.NativePackageValuePageCodec;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Root.RootCodecDependencies;
import java.io.IOException;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Real native packages reconstructed without a loader, defaults, or original target dependencies.
 */
@RunWith(JUnit4.class)
public final class NativePackageSerializationProbeTest extends BuildIntegrationTestCase {
  private static final String SCHEMA_ID = "native-package-test-runtime-v1";

  @Test
  public void nativePackageRoundTripsWithFreshClosedTargetIdentities() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    Package original = loaded("native");
    ObjectCodecs codecs = codecs(SCHEMA_ID);
    var bytes = codecs.serializeMemoized(new PackageValue(original));

    // A decoder has no loader callback, and even the original BUILD source is now unusable.
    write("native/BUILD", "fail('Package decoding must not evaluate BUILD')");
    Package first = ((PackageValue) codecs.deserializeMemoized(bytes)).getPackage();
    Package second = ((PackageValue) codecs(SCHEMA_ID).deserializeMemoized(bytes)).getPackage();
    assertClosure(original, first);
    assertClosure(original, second);
    assertClosure(first, second);
    assertThat(loaded("native")).isSameInstanceAs(original);

    Rule genrule = (Rule) first.getTarget("generate");
    assertThat(genrule.isAttributeValueExplicitlySpecified("local")).isTrue();
    assertThat(genrule.isAttributeValueExplicitlySpecified("output_to_bindir")).isFalse();
    assertThat(genrule.getOutputFiles().stream().map(Target::getName).toList())
        .containsExactly("first.out", "second.out")
        .inOrder();
    assertThat(first.getMacrosById()).isEmpty();
    assertThat(first.containsErrors()).isFalse();
    assertThat(first.getFailureDetail()).isNull();
  }

  @Test
  public void rejectsDifferentRuntimeSchemaIdentity() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    var bytes = codecs(SCHEMA_ID).serializeMemoized(new PackageValue(loaded("native")));
    SerializationException failure =
        assertThrows(
            SerializationException.class,
            () -> codecs("another-runtime").deserializeMemoized(bytes));
    assertThat(failure).hasMessageThat().contains("runtime/schema mismatch");
  }

  @Test
  public void boundedNativePageRestoresClosedOwnershipWithoutEvaluatingBuild() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    Package original = loaded("native");
    PackageIdentifier key = original.getPackageIdentifier();
    var value = new PackageValue(original);
    var pageCodec = pageCodec(SCHEMA_ID, 1 << 20);
    var metadata = original.getMetadata();
    var declarations = original.getDeclarations();
    assertThat(pageCodec.unsupportedReason(key, value)).isNull();
    assertThat(pageCodec.unsupportedReason(key, value)).isNull();
    assertThat(original.getMetadata()).isSameInstanceAs(metadata);
    assertThat(original.getDeclarations()).isSameInstanceAs(declarations);
    byte[] bytes = pageCodec.encode(key, value);
    assertThat(bytes.length).isAtMost(pageCodec.maximumBytes());
    assertThat(pageCodec.identity()).contains(SCHEMA_ID);
    write("native/BUILD", "fail('page decode must not execute BUILD')");
    Package first = pageCodec.decode(key, bytes).getPackage();
    Package second = pageCodec(SCHEMA_ID, 1 << 20).decode(key, bytes).getPackage();
    assertClosure(original, first);
    assertClosure(first, second);
    for (Target target : original.getTargets()) {
      // Labels remain graph-canonical; actual targets/packages are freshly reconstructed.
      assertThat(first.getTarget(target.getName()).getLabel()).isSameInstanceAs(target.getLabel());
      assertThat(second.getTarget(target.getName()).getLabel()).isSameInstanceAs(target.getLabel());
    }
    assertThat(loaded("native")).isSameInstanceAs(original);
  }

  @Test
  public void pageEnvelopeRejectsWrongKeyRuntimeAndMalformedBytes() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    var value = new PackageValue(loaded("native"));
    var key = value.getPackage().getPackageIdentifier();
    var pageCodec = pageCodec(SCHEMA_ID, 1 << 20);
    byte[] bytes = pageCodec.encode(key, value);
    var anotherKey = PackageIdentifier.createInMainRepo("another");
    assertThat(assertThrows(IOException.class, () -> pageCodec.decode(anotherKey, bytes)))
        .hasMessageThat()
        .contains("package key mismatch");
    assertThat(
            assertThrows(
                IOException.class, () -> pageCodec("another-runtime", 1 << 20).decode(key, bytes)))
        .hasMessageThat()
        .contains("runtime/schema/registry identity mismatch");
    byte[] unknownEnvelope = bytes.clone();
    unknownEnvelope[0] ^= 1;
    assertThat(assertThrows(IOException.class, () -> pageCodec.decode(key, unknownEnvelope)))
        .hasMessageThat()
        .contains("unknown native package page envelope");
    assertThrows(
        IOException.class, () -> pageCodec.decode(key, Arrays.copyOf(bytes, bytes.length - 1)));
    assertThrows(
        IOException.class, () -> pageCodec.decode(key, Arrays.copyOf(bytes, bytes.length + 1)));
    assertThrows(IOException.class, () -> pageCodec.decode(key, new byte[0]));
  }

  @Test
  public void pageByteCeilingRejectsEncodingAndOversizedInputBeforeDecoding() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    var value = new PackageValue(loaded("native"));
    var key = value.getPackage().getPackageIdentifier();
    var tinyPage = pageCodec(SCHEMA_ID, 128);
    assertThrows(IOException.class, () -> tinyPage.encode(key, value));
    byte[] bytes = pageCodec(SCHEMA_ID, 1 << 20).encode(key, value);
    assertThat(bytes.length).isGreaterThan(tinyPage.maximumBytes());
    assertThat(assertThrows(IOException.class, () -> tinyPage.decode(key, bytes)))
        .hasMessageThat()
        .contains("exceeds configured page limit");
    assertThrows(IllegalArgumentException.class, () -> pageCodec(SCHEMA_ID, 0));
    assertThrows(IllegalArgumentException.class, () -> pageCodec(SCHEMA_ID, (32 << 20) + 1));
  }

  @Test
  public void pageEligibilityRejectsForeignIdentityAndOpaqueValueSubtype() throws Exception {
    writeNativeFixture();
    buildTarget("//native:files");
    var value = new PackageValue(loaded("native"));
    var key = value.getPackage().getPackageIdentifier();
    var pageCodec = pageCodec(SCHEMA_ID, 1 << 20);
    var anotherKey = PackageIdentifier.createInMainRepo("another");
    assertThat(pageCodec.unsupportedReason(anotherKey, value)).isEqualTo("package key mismatch");
    assertThrows(IOException.class, () -> pageCodec.encode(anotherKey, value));
    var foreignFs =
        new NativePackageValuePageCodec(
            new Scratch().getFileSystem(), getRuntime().getRuleClassProvider(), SCHEMA_ID, 1 << 20);
    assertThat(foreignFs.unsupportedReason(key, value))
        .isEqualTo("package belongs to another filesystem");
    assertThrows(IOException.class, () -> foreignFs.encode(key, value));
    PackageValue opaque = new PackageValue(value.getPackage()) {};
    assertThat(pageCodec.unsupportedReason(key, opaque)).contains("opaque state");
    assertThrows(IOException.class, () -> pageCodec.encode(key, opaque));
  }

  @Test
  public void rejectsSelectStoredInOtherwiseNativePackage() throws Exception {
    write("selected/input.txt", "input");
    write("selected/other.txt", "other");
    write(
        "conditions/BUILD",
        "config_setting(name='on', define_values={'skywalker_codec': 'enabled'},"
            + " visibility=['//visibility:public'])");
    write(
        "selected/BUILD",
        "filegroup(name='files', srcs=select({'//conditions:on': ['other.txt'],"
            + " '//conditions:default': ['input.txt']}))");
    buildTarget("//selected:files");
    SerializationException failure = assertUnsupported("selected");
    assertThat(failure).hasMessageThat().contains("stored attribute kind");
  }

  @Test
  public void rejectsLoadedStarlarkRulesAndMacroPackages() throws Exception {
    write(
        "extension/defs.bzl",
        """
        def _impl(ctx):
            return []
        custom = rule(implementation = _impl)
        def make_native(name):
            native.filegroup(name = name)
        """);
    write(
        "extension/BUILD",
        "load(':defs.bzl', 'custom', 'make_native')",
        "custom(name='custom')",
        "make_native(name='macro')");
    buildTarget("//extension:custom", "//extension:macro");
    assertThat(assertUnsupported("extension")).hasMessageThat().contains("BZL loads");
  }

  @Test
  public void rejectsErrorfulPackageEvenWhenNativeTargetExists() throws Exception {
    write("broken/BUILD", "filegroup(name='files')", "fail('intentional fixture error')");
    assertThrows(TargetParsingException.class, () -> buildTarget("//broken:files"));
    assertThat(loaded("broken").containsErrors()).isTrue();
    assertThat(assertUnsupported("broken")).hasMessageThat().contains("errorful package");
  }

  private SerializationException assertUnsupported(String name) throws Exception {
    PackageValue value = new PackageValue(loaded(name));
    SerializationException failure =
        assertThrows(
            SerializationException.class, () -> codecs(SCHEMA_ID).serializeMemoized(value));
    var pageCodec = pageCodec(SCHEMA_ID, 1 << 20);
    var key = value.getPackage().getPackageIdentifier();
    assertThat(pageCodec.unsupportedReason(key, value)).isEqualTo(failure.getMessage());
    assertThat(assertThrows(IOException.class, () -> pageCodec.encode(key, value)))
        .hasMessageThat()
        .contains(failure.getMessage());
    return failure;
  }

  private NativePackageValuePageCodec pageCodec(String identity, int maximumBytes) {
    return new NativePackageValuePageCodec(
        fileSystem, runtimeWrapper.getRuntime().getRuleClassProvider(), identity, maximumBytes);
  }

  private Package loaded(String name) throws Exception {
    return checkNotNull(
        getSkyframeExecutor().getExistingPackage(PackageIdentifier.createInMainRepo(name)));
  }

  private ObjectCodecs codecs(String identity) {
    var serializer =
        new NativePackageSerializer(runtimeWrapper.getRuntime().getRuleClassProvider(), identity);
    // These are the complete decode dependencies: no package/target/graph or BUILD callback.
    return new ObjectCodecs(
        AutoRegistry.get().getBuilder().addReferenceConstant(fileSystem).build(),
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, fileSystem)
            .put(RootCodecDependencies.class, new RootCodecDependencies())
            .put(PackageCodecDependencies.class, new SimplePackageCodecDependencies(serializer))
            .build());
  }

  private void writeNativeFixture() throws Exception {
    write("native/source.txt", "source");
    write("native/implicit.txt", "implicit");
    write(
        "native/BUILD",
        """
        package(default_visibility = ["//visibility:private"], features = ["codec_feature"])
        exports_files(["source.txt"], visibility = ["//visibility:public"])
        genrule(
            name = "generate",
            srcs = ["source.txt", "implicit.txt"],
            outs = ["first.out", "second.out"],
            cmd = "cat $(SRCS) > $(location first.out); cp $(location first.out) $(location second.out)",
            local = False,
            tags = ["native", "codec"],
            visibility = ["//visibility:public"],
        )
        filegroup(name = "files", srcs = [":generate"])
        """);
  }

  private static void assertClosure(Package original, Package restored) throws Exception {
    assertThat(restored).isNotSameInstanceAs(original);
    assertThat(restored.getMetadata()).isEqualTo(original.getMetadata());
    assertThat(restored.getDeclarations()).isEqualTo(original.getDeclarations());
    assertThat(restored.getComputationSteps()).isEqualTo(original.getComputationSteps());
    assertThat(restored.getPackageOverhead()).isEqualTo(original.getPackageOverhead());
    assertThat(restored.getTargets().stream().map(Target::getName).toList())
        .containsExactlyElementsIn(original.getTargets().stream().map(Target::getName).toList())
        .inOrder();
    assertThat(restored.getBuildFile())
        .isSameInstanceAs(restored.getTarget(restored.getBuildFileLabel().getName()));
    for (Target before : original.getTargets()) {
      Target after = restored.getTarget(before.getName());
      assertThat(after).isNotSameInstanceAs(before);
      assertThat(after.getClass()).isEqualTo(before.getClass());
      assertThat(after.getPackageoid()).isSameInstanceAs(restored);
      assertThat(after.getLabel()).isEqualTo(before.getLabel());
      assertThat(after.getLocation()).isEqualTo(before.getLocation());
      assertThat(after.getTargetKind()).isEqualTo(before.getTargetKind());
      assertThat(after.getVisibility()).isEqualTo(before.getVisibility());
      assertThat(restored.getDeclaringPackageForTargetIfInMacro(after)).isNull();
      assertThat(hasMacroInformation(restored, after))
          .isEqualTo(hasMacroInformation(original, before));
      if (before instanceof Rule rule) {
        Rule copy = (Rule) after;
        assertThat(copy.getRuleClassObject()).isSameInstanceAs(rule.getRuleClassObject());
        assertThat(copy.getRuleClassObject().isStarlark()).isFalse();
        assertThat(copy.reconstructCallStack()).isEqualTo(rule.reconstructCallStack());
        for (var attribute : rule.getAttributes()) {
          assertThat(copy.getAttr(attribute.getName(), attribute.getType()))
              .isEqualTo(rule.getAttr(attribute.getName(), attribute.getType()));
          assertThat(copy.isAttributeValueExplicitlySpecified(attribute))
              .isEqualTo(rule.isAttributeValueExplicitlySpecified(attribute));
        }
        assertThat(copy.getOutputFiles().stream().map(Target::getLabel).toList())
            .containsExactlyElementsIn(
                rule.getOutputFiles().stream().map(Target::getLabel).toList())
            .inOrder();
        assertThat(copy.getExplicitOutputFileMap().keySet())
            .containsExactlyElementsIn(rule.getExplicitOutputFileMap().keySet())
            .inOrder();
        for (String key : rule.getExplicitOutputFileMap().keySet()) {
          assertThat(
                  copy.getExplicitOutputFileMap().get(key).stream().map(Target::getLabel).toList())
              .containsExactlyElementsIn(
                  rule.getExplicitOutputFileMap().get(key).stream().map(Target::getLabel).toList())
              .inOrder();
        }
        for (OutputFile output : copy.getOutputFiles()) {
          assertThat(output).isSameInstanceAs(restored.getTarget(output.getName()));
          assertThat(output.getGeneratingRule()).isSameInstanceAs(copy);
        }
      } else if (before instanceof OutputFile output) {
        OutputFile copy = (OutputFile) after;
        assertThat(copy.getKind()).isEqualTo(output.getKind());
        assertThat(copy.getGeneratingRule())
            .isSameInstanceAs(restored.getTarget(output.getGeneratingRule().getName()));
      } else if (before instanceof InputFile input) {
        InputFile copy = (InputFile) after;
        assertThat(copy.isVisibilitySpecified()).isEqualTo(input.isVisibilitySpecified());
        assertThat(copy.isLicenseSpecified()).isEqualTo(input.isLicenseSpecified());
        assertThat(copy.getRawVisibility()).isEqualTo(input.getRawVisibility());
        assertThat(copy.isBuildFile()).isEqualTo(input.isBuildFile());
      }
    }
  }

  private static boolean hasMacroInformation(Package pkg, Target target) {
    try {
      assertThat(pkg.getDeclaringMacroForTarget(target)).isNull();
      return true;
    } catch (IllegalStateException unavailable) {
      return false;
    }
  }
}
