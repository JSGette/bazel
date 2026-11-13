// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.initializeAnalysisCodecRegistryBuilder;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.makeReferenceConstants;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.fromBytesWithSkyframe;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.toBytesMemoizedAndBlocking;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.ArtifactSerializationContext;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.collect.nestedset.Depset;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetOwnerScope;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutorOwner;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.RuleClassProvider;
import com.google.devtools.build.lib.packages.StarlarkInfo;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.pkgcache.PackagePathCodecDependencies;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.BzlLoadValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.PackageValue;
import com.google.devtools.build.lib.skyframe.PrerequisitePackageFunction;
import com.google.devtools.build.lib.skyframe.serialization.DynamicCodec;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueCache;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueService;
import com.google.devtools.build.lib.skyframe.serialization.InMemoryFingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.PlatformConfigurationProvider;
import com.google.devtools.build.lib.skyframe.serialization.analysis.DefaultPlatformConfigurationProvider;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Measures real completed Bazel values without evicting or clearing anything from the live graph.
 *
 * <p>A successful decode may still consult live Skyframe dependencies, codec context, and artifact
 * interners. Every such Skyframe lookup is reported. Success here is a prerequisite for a reload
 * protocol, not a claim that an arbitrary live node can safely be replaced by the decoded value.
 */
@RunWith(JUnit4.class)
public final class NativeSerializationProbeTest extends BuildIntegrationTestCase {
  private static final PackageIdentifier PROBE_PACKAGE =
      PackageIdentifier.createInMainRepo("probe");
  private static final List<String> TARGETS =
      List.of("one", "two", "exec_tool", "files", "leaf", "left", "right", "top");
  private final CompressionServiceImpl compression = new CompressionServiceImpl();
  private final SafeExecutorOwner serializationExecutor =
      new SafeExecutorOwner(Executors.newFixedThreadPool(2));
  private ImmutableClassToInstanceMap<Object> dependencies;
  private ObjectCodecs codecs;

  @After
  public void stopSerializationExecutor() {
    serializationExecutor.shutdownNow();
    assertThat(serializationExecutor.awaitTermination(Duration.ofSeconds(10))).isTrue();
  }

  @Test
  public void completedNativeValuesAndMixedProviderBranches() throws Exception {
    createFixture();
    assertThat(buildTarget("//probe:top").getSuccess()).isTrue();
    initializeCodecs();
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    var originalValues = new LinkedHashMap<String, ConfiguredTargetValue>();
    var restoredValues = new LinkedHashMap<String, Observation>();
    var actions = new ArrayList<Map.Entry<SkyKey, ActionExecutionValue>>();
    var graphTypes = new TreeMap<String, Integer>();

    // This is deliberately instrumentation of a completed test graph, never an admission algorithm.
    for (var entry : graph.getDoneValues().entrySet()) {
      graphTypes.merge(entry.getValue().getClass().getName(), 1, Integer::sum);
      if (entry.getKey() instanceof ConfiguredTargetKey key
          && key.getLabel().getPackageIdentifier().equals(PROBE_PACKAGE)
          && TARGETS.contains(key.getLabel().getName())) {
        originalValues.put(key.getLabel().getName(), (ConfiguredTargetValue) entry.getValue());
      }
      if (entry.getKey() instanceof ActionLookupData key
          && key.getActionLookupKey().getLabel() != null
          && key.getActionLookupKey().getLabel().getPackageIdentifier().equals(PROBE_PACKAGE)
          && entry.getValue() instanceof ActionExecutionValue value) {
        actions.add(Map.entry(entry.getKey(), value));
      }
    }
    emit("GRAPH_TYPES", graphTypes.toString());
    assertThat(originalValues.keySet()).containsExactlyElementsIn(TARGETS);
    for (String name : TARGETS) {
      restoredValues.put(name, observe("native://probe:" + name, originalValues.get(name), codecs));
    }
    actions.sort(Comparator.comparing(entry -> entry.getKey().getCanonicalName()));
    var actionCopies = new ArrayList<Observation>();
    for (var entry : actions) {
      actionCopies.add(
          observe("native:" + entry.getKey().getCanonicalName(), entry.getValue(), codecs));
    }

    var packageValue = (PackageValue) graph.getDoneValues().get(PROBE_PACKAGE);
    assertThat(packageValue).isNotNull();
    Observation nativePackage = observe("native:PackageValue", packageValue, codecs);
    // An exploratory override is kept visibly separate from the supported native registry.
    var exploratoryCodecs =
        new ObjectCodecs(
            codecs.getCodecRegistry().getBuilder().add(new DynamicCodec(Package.class)).build(),
            dependencies);
    observe("EXPLORATORY_ONLY:PackageValue:DynamicCodec", packageValue, exploratoryCodecs);

    // Report the entire attempted slice before asserting, so a failed gate preserves its gaps.
    for (String name : TARGETS) {
      Observation observation = restoredValues.get(name);
      assertWithMessage(observation.failure())
          .that(observation.restored())
          .isInstanceOf(ConfiguredTargetValue.class);
      var original = originalValues.get(name);
      var restored = (ConfiguredTargetValue) observation.restored();
      assertThat(restored.getConfiguredTarget().getLabel())
          .isEqualTo(original.getConfiguredTarget().getLabel());
      assertThat(restored.getConfiguredTarget().getConfigurationKey())
          .isEqualTo(original.getConfiguredTarget().getConfigurationKey());
      assertThat(
              restored
                  .getConfiguredTarget()
                  .getProvider(FileProvider.class)
                  .getFilesToBuild()
                  .toList())
          .containsExactlyElementsIn(
              original
                  .getConfiguredTarget()
                  .getProvider(FileProvider.class)
                  .getFilesToBuild()
                  .toList());
      assertThat(graph.getDoneValues().values()).contains(original);
      emit(
          "VALUE_CAPABILITIES",
          name,
          "transitivePackagesOriginallyPresent=" + (original.getTransitivePackages() != null),
          "transitivePackagesRestored=" + (restored.getTransitivePackages() != null));
    }
    assertThat(actions).hasSize(2);
    for (int i = 0; i < actions.size(); i++) {
      Observation observation = actionCopies.get(i);
      assertWithMessage(observation.failure())
          .that(observation.restored())
          .isInstanceOf(ActionExecutionValue.class);
      assertThat((ActionExecutionValue) observation.restored())
          .isEqualTo(actions.get(i).getValue());
    }
    // The default Bazel package codec depends on an exporter absent from this registry.
    assertThat(nativePackage.restored()).isNull();
    assertThat(nativePackage.failure()).contains("PackageCodecDependencies");

    checkMixedProviderBranches(originalValues, restoredValues);
    checkNegativeControls();
  }

  private void checkMixedProviderBranches(
      Map<String, ConfiguredTargetValue> original, Map<String, Observation> restored)
      throws Exception {
    var liveLeft = provider(original.get("left"));
    var liveRight = provider(original.get("right"));
    var decodedRight = provider((ConfiguredTargetValue) restored.get("right").restored());
    assertThat(liveLeft).isSameInstanceAs(liveRight);
    assertThat(decodedRight).isNotSameInstanceAs(liveRight);
    var liveItems = (Depset) liveLeft.getValue("items");
    var decodedItems = (Depset) decodedRight.getValue("items");
    assertThat(liveItems.getSet().getOwner()).isNotNull();
    assertThat(decodedItems).isNotSameInstanceAs(liveItems);
    assertThat(decodedItems).isEqualTo(liveItems);
    assertThat(decodedItems.hashCode()).isEqualTo(liveItems.hashCode());
    assertThat(decodedItems.getSet().getOwner()).isEqualTo(liveItems.getSet().getOwner());
    assertThat(decodedItems.getSet().getIndex()).isEqualTo(liveItems.getSet().getIndex());
    // Schemaful providers store NestedSet, not its Depset wrapper. Their getter reconstructs a
    // fresh wrapper even on the unchanged live provider (StarlarkInfoWithSchema#getValue).
    // The alias that must survive serialization is the underlying stored NestedSet.
    assertThat(liveLeft.getValue("items")).isNotSameInstanceAs(liveItems);
    assertThat(((Depset) liveLeft.getValue("duplicate")).getSet())
        .isSameInstanceAs(liveItems.getSet());
    assertThat(decodedRight.getValue("items")).isNotSameInstanceAs(decodedItems);
    assertThat(((Depset) decodedRight.getValue("duplicate")).getSet())
        .isSameInstanceAs(decodedItems.getSet());

    // These are actual provider instances returned on two branches of the built diamond.
    assertThat(NestedSetBuilder.stableOrder().add(liveLeft).add(decodedRight).build().toList())
        .hasSize(1);
    var liveBoxed = ((Depset) liveLeft.getValue("boxed")).getSet();
    var restoredBoxed = ((Depset) decodedRight.getValue("boxed")).getSet();
    assertThat(
            NestedSetBuilder.stableOrder()
                .addAll(liveBoxed.toList())
                .addAll(restoredBoxed.toList())
                .build()
                .toList())
        .hasSize(1);

    // A second cold deserializer must preserve equality without reusing its predecessor's cache.
    var second = observe("native:independent-second-copy:right", original.get("right"), codecs);
    var secondProvider = provider((ConfiguredTargetValue) second.restored());
    assertThat(secondProvider).isEqualTo(decodedRight);
    assertThat(secondProvider).isNotSameInstanceAs(decodedRight);
    assertThat(
            NestedSetBuilder.stableOrder()
                .add(liveLeft)
                .add(decodedRight)
                .add(secondProvider)
                .build()
                .toList())
        .hasSize(1);
    emit("IDENTITY", "mixed_live_restored_provider_and_struct_dedup=PASS", "cold_reader_count=2");
  }

  private void checkNegativeControls() throws Exception {
    NestedSet<String> unowned = NestedSetBuilder.<String>stableOrder().add("unowned").build();
    assertThat(unowned.getOwner()).isNull();
    Observation rejected = observe("NEGATIVE_CONTROL:unowned_nested_set", unowned, codecs);
    assertThat(rejected.restored()).isNull();
    assertThat(rejected.failure()).contains("NestedSet without owner");

    NestedSet<String> sentinel;
    try (var ignored = NestedSetOwnerScope.enterWithoutIdentity()) {
      sentinel = NestedSetBuilder.<String>stableOrder().add("sentinel").build();
    }
    Observation sentinelCopy = observe("NEGATIVE_CONTROL:sentinel_nested_set", sentinel, codecs);
    assertWithMessage(sentinelCopy.failure())
        .that(sentinelCopy.restored())
        .isInstanceOf(NestedSet.class);
    var decoded = (NestedSet<?>) sentinelCopy.restored();
    assertThat(decoded.toList()).containsExactlyElementsIn(sentinel.toList());
    assertThat(decoded).isNotEqualTo(sentinel);
    emit("IDENTITY", "sentinel_keeps_reference_equality=PASS", "unowned_rejected=PASS");
  }

  private static StarlarkInfo provider(ConfiguredTargetValue value) {
    var key =
        new StarlarkProvider.Key(
            BzlLoadValue.keyForBuild(Label.parseCanonicalUnchecked("//probe:defs.bzl")),
            "ProbeInfo");
    return (StarlarkInfo) value.getConfiguredTarget().get(key);
  }

  private void initializeCodecs() {
    var ruleClassProvider = runtimeWrapper.getRuntime().getRuleClassProvider();
    var targetOptions = getTargetConfigurationFromLastBuildResult().getOptions();
    BuildOptions execOptions =
        getSkyframeExecutor().getEvaluator().getInMemoryGraph().getDoneValues().values().stream()
            .filter(BuildConfigurationValue.class::isInstance)
            .map(BuildConfigurationValue.class::cast)
            .filter(BuildConfigurationValue::isExecConfiguration)
            .map(BuildConfigurationValue::getOptions)
            .findFirst()
            .orElseThrow(() -> new AssertionError("fixture did not produce an exec configuration"));
    var platforms =
        new DefaultPlatformConfigurationProvider(
            targetOptions.get(PlatformOptions.class).computeTargetPlatform(),
            targetOptions,
            execOptions);
    dependencies =
        ImmutableClassToInstanceMap.builder()
            .put(
                ArtifactSerializationContext.class,
                getSkyframeExecutor().getSkyframeBuildView().getArtifactFactory()
                    ::getSourceArtifact)
            .put(RuleClassProvider.class, ruleClassProvider)
            .put(Root.RootCodecDependencies.class, new Root.RootCodecDependencies())
            .put(PackagePathCodecDependencies.class, getSkyframeExecutor()::getPackagePathEntries)
            .put(PrerequisitePackageFunction.class, getSkyframeExecutor()::getExistingPackage)
            .put(BuildOptions.class, targetOptions)
            .put(PlatformConfigurationProvider.class, platforms)
            .build();
    codecs =
        new ObjectCodecs(
            initializeAnalysisCodecRegistryBuilder(
                    ruleClassProvider,
                    makeReferenceConstants(
                        getDirectories(), ruleClassProvider, getWorkspace().getBaseName()))
                .build(),
            dependencies);
  }

  private FingerprintValueService freshService(InMemoryFingerprintValueStore store) {
    return new FingerprintValueService(
        serializationExecutor,
        store,
        new FingerprintValueCache(FingerprintValueCache.SyncMode.NOT_LINKED),
        FingerprintValueService.NONPROD_FINGERPRINTER);
  }

  private record Observation(Object restored, String failure) {}

  private Observation observe(String key, Object original, ObjectCodecs selectedCodecs)
      throws IOException {
    var store = new InMemoryFingerprintValueStore();
    ByteString rootBytes = ByteString.EMPTY;
    var liveLookups = new ArrayList<String>();
    var deniedLookups = new ArrayList<String>();
    String codec = "unknown";
    String noSkyframeDecode = "not_attempted";
    String failure = "";
    Object restored = null;
    try {
      // The registry returns a package-private descriptor; its record toString names the codec.
      codec =
          String.valueOf(
              (Object) selectedCodecs.getCodecRegistry().getCodecDescriptorForObject(original));
      rootBytes =
          toBytesMemoizedAndBlocking(selectedCodecs, compression, freshService(store), original);
      try {
        fromBytesWithSkyframe(
            selectedCodecs,
            compression,
            freshService(store),
            missing -> {
              deniedLookups.add(missing.getCanonicalName());
              return null;
            },
            rootBytes);
        noSkyframeDecode = "PASS_WITH_CODEC_CONTEXT";
      } catch (Exception e) {
        noSkyframeDecode = "FAILED:" + failureChain(e);
      }
      restored =
          fromBytesWithSkyframe(
              selectedCodecs,
              compression,
              freshService(store),
              required -> {
                liveLookups.add(required.getCanonicalName());
                try {
                  return getSkyframeExecutor().getEvaluator().getExistingValue(required);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(e);
                }
              },
              rootBytes);
    } catch (Exception e) {
      failure = failureChain(e);
    }
    List<Integer> chunkSizes =
        store.fingerprintToContents.values().stream().map(ByteString::size).sorted().toList();
    captureEncodedRecords(key, rootBytes, store);
    emit(
        "VALUE",
        key,
        original.getClass().getName(),
        codec,
        restored == null ? "UNSUPPORTED_OR_FAILED" : "ROUNDTRIP_WITH_LIVE_DEPENDENCIES",
        "root_bytes=" + rootBytes.size(),
        "chunk_count=" + chunkSizes.size(),
        "chunk_bytes=" + chunkSizes.stream().mapToLong(Integer::longValue).sum(),
        "chunk_sizes=" + chunkSizes,
        "no_skyframe_decode=" + noSkyframeDecode,
        "denied_lookup_keys=" + deniedLookups,
        "live_lookup_keys=" + liveLookups,
        "restored_type=" + (restored == null ? "none" : restored.getClass().getName()),
        failure);
    return new Observation(restored, failure);
  }

  /**
   * Real opaque records for later storage comparisons; these are not standalone valid SkyValues.
   */
  private static void captureEncodedRecords(
      String key, ByteString root, InMemoryFingerprintValueStore store) throws IOException {
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    if (outputs == null) {
      return;
    }
    String id;
    try {
      id =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(key.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
    Path directory = Path.of(outputs, "native-record-captures", id);
    Files.createDirectories(directory);
    Files.writeString(directory.resolve("attempt.txt"), key, StandardCharsets.UTF_8);
    Files.write(directory.resolve("root.bin"), root.toByteArray());
    for (var chunk : store.fingerprintToContents.entrySet()) {
      Files.write(
          directory.resolve(
              "chunk-" + HexFormat.of().formatHex(chunk.getKey().toByteArray()) + ".bin"),
          chunk.getValue().toByteArray());
    }
    emit(
        "CAPTURE",
        key,
        "native-record-captures/" + id,
        "validity=consult_VALUE_status_and_codec_context");
  }

  private static String failureChain(Exception error) {
    var parts = new ArrayList<String>();
    for (Throwable current = error; current != null; current = current.getCause()) {
      parts.add(current.getClass().getName() + ":" + current.getMessage());
    }
    return String.join(" <- ", parts);
  }

  private static void emit(String... fields) throws IOException {
    var escaped = new ArrayList<String>();
    for (String field : fields) {
      escaped.add(
          field
              .replace("\\", "\\\\")
              .replace("\t", "\\t")
              .replace("\n", "\\n")
              .replace("\r", "\\r"));
    }
    String line = "SKYWALKER_NATIVE_CODEC\t" + String.join("\t", escaped) + "\n";
    System.err.print(line);
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    if (outputs != null) {
      Path destination = Path.of(outputs, "native-serialization-observations.tsv");
      Files.createDirectories(destination.getParent());
      Files.writeString(
          destination,
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    }
  }

  private void createFixture() throws Exception {
    write("probe/input.txt", "source");
    write(
        "probe/defs.bzl",
        """
        ProbeInfo = provider(fields = ["items", "duplicate", "boxed"])
        def _leaf(ctx):
            items = depset(["stable", "leaf"])
            return [ProbeInfo(items = items, duplicate = items,
                              boxed = depset([struct(items = items)])),
                    DefaultInfo(files = depset(ctx.files.srcs))]
        # An actual exec-configured rule dependency supplies the native codec baseline.
        # A source-file tool alone is unconfigured and does not create that graph value.
        leaf = rule(implementation = _leaf, attrs = {
            "srcs": attr.label_list(allow_files = True),
            "_tool": attr.label(default = "//probe:exec_tool", cfg = "exec"),
        })
        def _forward(ctx):
            return [ctx.attr.dep[ProbeInfo], DefaultInfo(files = ctx.attr.dep[DefaultInfo].files)]
        forward = rule(implementation = _forward, attrs = {"dep": attr.label(providers = [ProbeInfo])})
        def _top(ctx):
            info = ctx.attr.left[ProbeInfo]
            merged = depset(transitive = [info.boxed, ctx.attr.right[ProbeInfo].boxed])
            return [ProbeInfo(items = info.items, duplicate = info.items, boxed = merged),
                    DefaultInfo(files = depset(transitive = [ctx.attr.left[DefaultInfo].files,
                                                             ctx.attr.right[DefaultInfo].files]))]
        top = rule(implementation = _top, attrs = {
            "left": attr.label(providers = [ProbeInfo]),
            "right": attr.label(providers = [ProbeInfo]),
        })
        """);
    write(
        "probe/BUILD",
        """
        load(":defs.bzl", "forward", "leaf", "top")
        genrule(name = "one", srcs = ["input.txt"], outs = ["one.out"], cmd = "cat $< > $@")
        genrule(name = "two", outs = ["two-a.out", "two-b.out"], cmd = "touch $(OUTS)")
        genrule(name = "exec_tool", outs = ["tool.out"], cmd = "touch $@")
        filegroup(name = "files", srcs = [":one", ":two", "input.txt"])
        leaf(name = "leaf", srcs = [":files"])
        forward(name = "left", dep = ":leaf")
        forward(name = "right", dep = ":leaf")
        top(name = "top", left = ":left", right = ":right")
        """);
  }
}
