// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.packages;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.devtools.build.lib.analysis.config.FeatureSet;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.LabelValidator;
import com.google.devtools.build.lib.packages.RuleOrMacroInstance.FrozenAttributes;
import com.google.devtools.build.lib.skyframe.serialization.DeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;
import net.starlark.java.eval.StarlarkInt;
import net.starlark.java.syntax.Location;

/**
 * Strict same-runtime codec for completed native genrule/filegroup packages.
 *
 * <p>This is a reconstruction experiment, not permission to evict a live package. Targets can
 * escape their PackageValue read and retain reference-sensitive package ownership. The service
 * retains only canonical native schemas and a caller-supplied runtime/schema identity; it has no
 * package loader, BUILD evaluator, original targets, or arbitrary callback dependency.
 *
 * <p>Decoding installs frozen attribute arrays and captured outputs directly. Canonical native
 * schema defaults remain available to normal later consumers, but no default or output function is
 * invoked while reconstructing the package. All payload callback objects are rejected.
 */
public final class NativePackageSerializer implements PackageSerializerInterface {
  private static final int FORMAT = 2;
  private static final int MAX_RECORDS = 100_000;
  private static final int MAX_ATTRIBUTES = 1024;
  private final ImmutableMap<String, RuleClass> nativeClasses;
  private final String runtimeIdentity;

  public NativePackageSerializer(RuleClassProvider provider, String runtimeIdentity) {
    checkArgument(!runtimeIdentity.isEmpty(), "A pinned runtime/schema identity is required");
    this.runtimeIdentity = runtimeIdentity;
    var classes = ImmutableMap.<String, RuleClass>builder();
    for (String name : List.of("genrule", "filegroup")) {
      RuleClass ruleClass = provider.getRuleClassMap().get(name);
      checkArgument(
          ruleClass != null && !ruleClass.isStarlark(), "Missing native schema: %s", name);
      classes.put(name, ruleClass);
    }
    nativeClasses = classes.buildOrThrow();
  }

  /**
   * Returns the exact strict-serializer rejection reason, or null for an eligible completed
   * package. This reads frozen state only; it does not serialize, mutate the package, or invoke
   * BUILD, attribute defaults, output functions, or arbitrary callbacks.
   */
  @Nullable
  public String unsupportedReason(Package pkg) {
    try {
      validatePackage(pkg);
      return null;
    } catch (SerializationException failure) {
      return failure.getMessage();
    }
  }

  @Override
  public void serialize(SerializationContext context, Package pkg, CodedOutputStream out)
      throws SerializationException, IOException {
    validatePackage(pkg);
    out.writeInt32NoTag(FORMAT);
    out.writeStringNoTag(runtimeIdentity);
    context.serialize(pkg.getMetadata(), out);
    writePackageArgs(context, pkg.getPackageArgs(), out);
    context.serialize(pkg.getMakeEnvironment(), out);
    out.writeInt64NoTag(pkg.getComputationSteps());
    out.writeInt64NoTag(pkg.getPackageOverhead().orElse(-1));
    out.writeBoolNoTag(pkg.hasFullMacroInformationForSerialization());
    var rules = new ArrayList<Rule>();
    var inputs = new ArrayList<InputFile>();
    for (Target target : pkg.getTargets()) {
      if (target instanceof Rule rule) {
        rules.add(rule);
      } else if (target instanceof InputFile input) {
        inputs.add(input);
      }
    }
    out.writeInt32NoTag(pkg.getTargets().size());
    out.writeInt32NoTag(rules.size());
    for (Rule rule : rules) {
      context.serialize(rule.getLabel(), out);
      context.serialize(rule.getLocation(), out);
      out.writeStringNoTag(rule.getRuleClass());
      writeSchema(rule.getAttributeProvider(), out);
      FrozenAttributes attrs = rule.snapshotFrozenAttributes();
      out.writeInt32NoTag(attrs.indices().length);
      for (int i = 0; i < attrs.indices().length; i++) {
        out.writeInt32NoTag(attrs.indices()[i]);
        context.serialize(attrs.values()[i], out);
      }
      out.writeInt32NoTag(attrs.explicitWords().length);
      for (long word : attrs.explicitWords()) {
        out.writeFixed64NoTag(word);
      }
      out.writeInt32NoTag(rule.getOutputFiles().size());
      for (OutputFile output : rule.getOutputFiles()) {
        context.serialize(output.getLabel(), out);
        out.writeStringNoTag(output.getOutputKey());
      }
    }
    out.writeInt32NoTag(inputs.size());
    for (InputFile input : inputs) {
      int kind =
          input.getClass() == InputFile.class
              ? 0
              : input.getClass() == PrivateVisibilityInputFile.class ? 1 : 2;
      out.writeInt32NoTag(kind);
      context.serialize(input.getLabel(), out);
      context.serialize(input.getLocation(), out);
      if (kind == 2) {
        context.serialize(input.getRawVisibility(), out);
        out.writeBoolNoTag(input.isLicenseSpecified());
      }
    }
  }

  @Override
  public Package deserialize(DeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    require(in.readInt32() == FORMAT, "unknown native package format");
    require(in.readStringRequireUtf8().equals(runtimeIdentity), "native runtime/schema mismatch");
    try {
      Package.Metadata metadata = context.deserialize(in);
      validateMetadata(metadata);
      PackageArgs args = readPackageArgs(context, in);
      ImmutableMap<String, String> makeEnv = context.deserialize(in);
      Package.Declarations declarations =
          new Package.Declarations.Builder()
              .setPackageArgs(args)
              .setMakeEnvironment(makeEnv)
              .setTransitiveLoads(ImmutableList.of())
              .build();
      long steps = in.readInt64();
      long overhead = in.readInt64();
      boolean fullMacroInformation = in.readBool();
      int targetCount = count(in, MAX_RECORDS);
      Package pkg = Package.newForNativeDeserialization(metadata, declarations);
      var targets = new TreeMap<String, Target>();
      int ruleCount = count(in, targetCount);
      for (int r = 0; r < ruleCount; r++) {
        Label label = context.deserialize(in);
        Location location = context.deserialize(in);
        String className = in.readStringRequireUtf8();
        RuleClass ruleClass = nativeClasses.get(className);
        require(ruleClass != null, "unsupported rule class " + className);
        readSchema(ruleClass.getAttributeProvider(), in);
        int storedCount = count(in, ruleClass.getAttributeProvider().getAttributeCount());
        int[] indices = new int[storedCount];
        Object[] values = new Object[storedCount];
        for (int i = 0; i < storedCount; i++) {
          indices[i] = in.readInt32();
          values[i] = context.deserialize(in);
          require(
              indices[i] >= 0 && indices[i] < ruleClass.getAttributeProvider().getAttributeCount(),
              "invalid stored attribute index");
          validateTypedLiteral(
              ruleClass.getAttributeProvider().getAttribute(indices[i]).getType(), values[i]);
        }
        long[] explicitWords =
            new long[count(in, (ruleClass.getAttributeProvider().getAttributeCount() + 63) / 64)];
        for (int i = 0; i < explicitWords.length; i++) {
          explicitWords[i] = in.readFixed64();
        }
        Rule rule = new Rule(pkg, label, ruleClass, location, /* interiorCallStack= */ null);
        rule.restoreFrozenAttributes(new FrozenAttributes(indices, values, explicitWords));
        addTarget(pkg, targets, rule);
        int outputs = count(in, targetCount);
        var outputFiles = ImmutableList.<OutputFile>builderWithExpectedSize(outputs);
        for (int o = 0; o < outputs; o++) {
          Label outputLabel = context.deserialize(in);
          String key = in.readStringRequireUtf8();
          require(className.equals("genrule") && key.equals("outs"), "unsupported output kind/key");
          OutputFile output = OutputFile.createExplicit(outputLabel, rule, key);
          addTarget(pkg, targets, output);
          outputFiles.add(output);
        }
        rule.restoreOutputFiles(outputFiles.build());
      }
      int inputs = count(in, targetCount);
      for (int i = 0; i < inputs; i++) {
        int kind = in.readInt32();
        Label label = context.deserialize(in);
        Location location = context.deserialize(in);
        InputFile input;
        if (kind == 0) {
          input = new InputFile(pkg, label, location);
        } else if (kind == 1) {
          input = new PrivateVisibilityInputFile(pkg, label, location);
        } else {
          require(kind == 2, "unknown input-file kind");
          RuleVisibility visibility = context.deserialize(in);
          validateVisibility(visibility);
          input =
              new VisibilityLicenseSpecifiedInputFile(
                  pkg, label, location, visibility, in.readBool());
        }
        addTarget(pkg, targets, input);
      }
      require(targets.size() == targetCount, "target table size mismatch");
      pkg.finishNativeDeserialization(
          ImmutableList.copyOf(targets.values()), steps, overhead, fullMacroInformation);
      validatePackage(pkg);
      return pkg;
    } catch (IllegalArgumentException
        | IllegalStateException
        | NullPointerException
        | ClassCastException e) {
      throw new SerializationException("Invalid native package payload", e);
    }
  }

  private void validatePackage(Package pkg) throws SerializationException {
    require(pkg.getClass() == Package.class, "package subtype");
    require(!pkg.containsErrors() && pkg.getFailureDetail() == null, "errorful package");
    require(
        pkg.getTargets() != null && pkg.getTargets().size() <= MAX_RECORDS,
        "incomplete/large package");
    require(pkg.getDeclarations().getClass() == Package.Declarations.class, "mutable declarations");
    require(pkg.getDeclarations().hasNoStarlarkLoadsForNativeSerialization(), "BZL loads");
    validateMetadata(pkg.getMetadata());
    require(
        pkg.getBuildFile().getLabel().equals(pkg.getMetadata().buildFileLabel()),
        "BUILD target/metadata label mismatch");
    require(pkg.getMacrosById().isEmpty(), "symbolic macros");
    require(pkg.getMacroNamespaceViolatingTargets().isEmpty(), "macro namespace state");
    require(pkg.getTargetsToDeclaringPackage().isEmpty(), "macro declaration state");
    validateVisibility(pkg.getPackageArgs().defaultVisibility());
    require(
        pkg.getPackageArgs().license() == null
            || pkg.getPackageArgs().license() == License.NO_LICENSE,
        "package license");
    for (Target target : pkg.getTargets()) {
      validateLabel(target.getLabel());
      require(target.getPackageoid() == pkg, "package-piece or foreign target ownership");
      if (target instanceof Rule rule) {
        require(rule.getClass() == Rule.class, "rule subtype");
        require(
            rule.getRuleClassObject() == nativeClasses.get(rule.getRuleClass()),
            "noncanonical/native rule class");
        require(!rule.getRuleClassObject().isStarlark(), "Starlark rule");
        require(rule.getInteriorCallStack() == null, "legacy macro/callstack");
        require(rule.isFrozen() && !rule.containsErrors(), "mutable/errorful rule");
        require(rule.getAttributeProvider().getAttributeCount() <= MAX_ATTRIBUTES, "large schema");
        FrozenAttributes attrs = rule.snapshotFrozenAttributes();
        for (int i = 0; i < attrs.indices().length; i++) {
          validateTypedLiteral(
              rule.getAttributeProvider().getAttribute(attrs.indices()[i]).getType(),
              attrs.values()[i]);
        }
        validateCapturedOutputs(rule, attrs);
        for (OutputFile output : rule.getOutputFiles()) {
          require(
              !output.isImplicit() && output.getOutputKey().equals("outs"),
              "implicit/nonstandard output");
          require(pkg.getTargetOrNull(output.getName()) == output, "output table alias mismatch");
        }
      } else if (target instanceof InputFile input) {
        require(
            input.getClass() == InputFile.class
                || input.getClass() == PrivateVisibilityInputFile.class
                || input.getClass() == VisibilityLicenseSpecifiedInputFile.class,
            "input-file subtype");
        validateVisibility(input.getRawVisibility());
      } else if (target instanceof OutputFile output) {
        require(!output.isImplicit(), "implicit output");
        require(
            pkg.getTargetOrNull(output.getGeneratingRule().getName()) == output.getGeneratingRule(),
            "foreign generating rule");
        require(output.getGeneratingRule().getOutputFiles().contains(output), "unlisted output");
      } else {
        throw new SerializationException(
            "Unsupported native package: target kind " + target.getTargetKind());
      }
    }
  }

  private static void validateLiteral(Object value) throws SerializationException {
    if (value instanceof Label label) {
      validateLabel(label);
      return;
    }
    if (value instanceof String
        || value instanceof Boolean
        || value instanceof StarlarkInt
        || value instanceof TriState
        || value == License.NO_LICENSE) {
      return;
    }
    if (value instanceof ImmutableList<?> list) {
      require(list.size() <= MAX_RECORDS, "large literal list");
      for (Object element : list) {
        validateLiteral(element);
      }
      return;
    }
    if (value instanceof ImmutableMap<?, ?> map) {
      require(map.size() <= MAX_RECORDS, "large literal map");
      for (var entry : map.entrySet()) {
        require(entry.getKey() instanceof String, "nonstring map key");
        validateLiteral(entry.getValue());
      }
      return;
    }
    throw new SerializationException(
        "Unsupported native package: stored attribute kind "
            + (value == null ? "null" : value.getClass().getName()));
  }

  private static void validateTypedLiteral(Type<?> type, Object value)
      throws SerializationException {
    // This rejects selectors/callbacks before the type-specific checks. No conversion, default
    // evaluation, or label resolution is performed on the frozen value.
    validateLiteral(value);
    try {
      if (type instanceof Type.ListType<?> listType) {
        require(value instanceof ImmutableList<?>, "stored attribute type mismatch: " + type);
        for (Object element : (ImmutableList<?>) value) {
          validateTypedLiteral(listType.getListElementType(), element);
        }
      } else if (type instanceof Type.DictType<?, ?> dictType) {
        require(value instanceof ImmutableMap<?, ?>, "stored attribute type mismatch: " + type);
        for (var entry : ((ImmutableMap<?, ?>) value).entrySet()) {
          validateTypedLiteral(dictType.getKeyType(), entry.getKey());
          validateTypedLiteral(dictType.getValueType(), entry.getValue());
        }
      } else {
        require(type.cast(value) == value, "stored attribute type mismatch: " + type);
      }
    } catch (ClassCastException failure) {
      throw new SerializationException(
          "Unsupported native package: stored attribute type mismatch: " + type, failure);
    }
  }

  private static void validateCapturedOutputs(Rule rule, FrozenAttributes attrs)
      throws SerializationException {
    if (!rule.getRuleClass().equals("genrule")) {
      require(rule.getOutputFiles().isEmpty(), "filegroup has captured outputs");
      return;
    }
    int outsIndex = rule.getAttributeProvider().getAttributeIndex("outs");
    // Native genrule's absent frozen outs is its empty constant default. Never invoke defaults.
    List<?> expected = ImmutableList.of();
    for (int i = 0; i < attrs.indices().length; i++) {
      if (attrs.indices()[i] == outsIndex) {
        expected = (ImmutableList<?>) attrs.values()[i];
        break;
      }
    }
    require(
        expected.size() == rule.getOutputFiles().size(),
        "captured outputs differ from frozen outs");
    for (int i = 0; i < expected.size(); i++) {
      require(
          rule.getOutputFiles().get(i).getLabel().equals(expected.get(i)),
          "captured outputs differ from frozen outs");
    }
  }

  private static void validateLabel(Label label) throws SerializationException {
    require(
        LabelValidator.validatePackageName(label.getPackageName()) == null,
        "invalid label package name");
    require(LabelValidator.validateTargetName(label.getName()) == null, "invalid target name");
  }

  private static void validateMetadata(Package.Metadata metadata) throws SerializationException {
    validateLabel(metadata.buildFileLabel());
    String buildName = metadata.buildFilename().getRootRelativePath().getBaseName();
    require(
        buildName.equals("BUILD") || buildName.equals("BUILD.bazel"), "unsupported BUILD basename");
    require(
        metadata.buildFileLabel().getPackageIdentifier().equals(metadata.packageIdentifier())
            && metadata.buildFileLabel().getName().equals(buildName),
        "BUILD metadata label mismatch");
    require(
        metadata.sourceRoot().asPath() != null
            && metadata
                .sourceRoot()
                .getRelative(metadata.packageIdentifier().getSourceRoot())
                .equals(metadata.getPackageDirectory()),
        "BUILD metadata source root mismatch");
  }

  private static void validateVisibility(RuleVisibility visibility) throws SerializationException {
    require(
        visibility == null
            || visibility == RuleVisibility.PUBLIC
            || visibility == RuleVisibility.PRIVATE,
        "nonconstant input/package visibility");
  }

  private static void writeSchema(AttributeProvider provider, CodedOutputStream out)
      throws IOException {
    out.writeInt32NoTag(provider.getAttributeCount());
    for (int i = 0; i < provider.getAttributeCount(); i++) {
      Attribute attr = provider.getAttribute(i);
      out.writeStringNoTag(attr.getName());
      out.writeStringNoTag(attr.getType().toString());
    }
  }

  private static void readSchema(AttributeProvider provider, CodedInputStream in)
      throws IOException, SerializationException {
    int count = count(in, MAX_ATTRIBUTES);
    require(count == provider.getAttributeCount(), "attribute schema count mismatch");
    for (int i = 0; i < count; i++) {
      Attribute attr = provider.getAttribute(i);
      require(in.readStringRequireUtf8().equals(attr.getName()), "attribute schema name mismatch");
      require(
          in.readStringRequireUtf8().equals(attr.getType().toString()),
          "attribute schema type mismatch");
    }
  }

  private static void addTarget(Package pkg, Map<String, Target> targets, Target target)
      throws SerializationException {
    validateLabel(target.getLabel());
    require(
        target.getLabel().getPackageIdentifier().equals(pkg.getPackageIdentifier()),
        "foreign target label");
    require(targets.putIfAbsent(target.getName(), target) == null, "duplicate target name");
    require(targets.size() <= MAX_RECORDS, "large target table");
  }

  private static int count(CodedInputStream in, int maximum)
      throws IOException, SerializationException {
    int count = in.readInt32();
    require(count >= 0 && count <= maximum, "invalid record count");
    return count;
  }

  private static void require(boolean condition, String reason) throws SerializationException {
    if (!condition) {
      throw new SerializationException("Unsupported native package: " + reason);
    }
  }

  private static void writePackageArgs(
      SerializationContext context, PackageArgs args, CodedOutputStream out)
      throws IOException, SerializationException {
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

  private static PackageArgs readPackageArgs(DeserializationContext context, CodedInputStream in)
      throws IOException, SerializationException {
    RuleVisibility visibility = context.deserialize(in);
    Boolean testOnly = context.deserialize(in);
    String deprecation = context.deserialize(in);
    FeatureSet features = context.deserialize(in);
    boolean hasLicense = in.readBool();
    Iterable<Label> compatible = context.deserialize(in);
    Iterable<Label> restricted = context.deserialize(in);
    List<Label> metadata = context.deserialize(in);
    Label transitiveVisibility = context.deserialize(in);
    String hdrsCheck = context.deserialize(in);
    var args = PackageArgs.builder().setFeatures(features);
    if (visibility != null) {
      args.setDefaultVisibility(visibility);
    }
    if (testOnly != null) {
      args.setDefaultTestOnly(testOnly);
    }
    if (deprecation != null) {
      args.setDefaultDeprecation(deprecation);
    }
    if (hasLicense) {
      args.setLicense(License.NO_LICENSE);
    }
    if (compatible != null) {
      args.setDefaultCompatibleWith(compatible);
    }
    if (restricted != null) {
      args.setDefaultRestrictedTo(restricted);
    }
    if (metadata != null) {
      args.setDefaultPackageMetadata(metadata);
    }
    if (transitiveVisibility != null) {
      args.setTransitiveVisibility(transitiveVisibility);
    }
    if (hdrsCheck != null) {
      args.setDefaultHdrsCheck(hdrsCheck);
    }
    return args.build();
  }
}
