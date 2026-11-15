// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.initializeAnalysisCodecRegistryBuilder;
import static com.google.devtools.build.lib.skyframe.serialization.SerializationRegistrySetupHelpers.makeReferenceConstants;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.fromBytesWithSkyframe;
import static com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.toBytesMemoizedAndBlocking;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableClassToInstanceMap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.ArtifactSerializationContext;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.analysis.ConfiguredTargetValue;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.FilesToRunProvider;
import com.google.devtools.build.lib.analysis.PlatformOptions;
import com.google.devtools.build.lib.analysis.RunfilesProvider;
import com.google.devtools.build.lib.analysis.actions.SpawnAction;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.collect.nestedset.Depset;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.compress.CompressionServiceImpl;
import com.google.devtools.build.lib.concurrent.safeexecutor.SafeExecutorOwner;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.RuleClassProvider;
import com.google.devtools.build.lib.packages.StarlarkInfo;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.pkgcache.PackagePathCodecDependencies;
import com.google.devtools.build.lib.skyframe.BzlLoadValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.serialization.AsyncDeserializationContext;
import com.google.devtools.build.lib.skyframe.serialization.DeferredObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueCache;
import com.google.devtools.build.lib.skyframe.serialization.FingerprintValueService;
import com.google.devtools.build.lib.skyframe.serialization.InMemoryFingerprintValueStore;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodec;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.PlatformConfigurationProvider;
import com.google.devtools.build.lib.skyframe.serialization.SerializationContext;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.analysis.DefaultPlatformConfigurationProvider;
import com.google.devtools.build.lib.skyframe.serialization.testutils.RoundTripping.MissingResultException;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Native configured-target closure probe, not live eviction or cross-process reuse.
 *
 * <p>The test-only outer codec preserves the local value's transitive package metadata instead of
 * the remote-analysis codec's reduced TargetData wrapper. Every constituent provider/action codec
 * remains upstream. Readers have copied configuration baselines and static runtime context, fresh
 * artifact construction and fresh memoization/fingerprint caches. Native-only readers deny every
 * Skyframe lookup; the exported-provider probe admits exactly one freshly loaded native definition
 * with the same transitive digest. No original target, package, action, provider, ArtifactFactory
 * or live graph is a reader dependency. The explicit definition probe does not establish a
 * production definition-validity or lifetime protocol.
 */
@RunWith(JUnit4.class)
public final class NativeConfiguredTargetSerializationProbeTest extends BuildIntegrationTestCase {
  private static final PackageIdentifier PROBE_PACKAGE =
      PackageIdentifier.createInMainRepo("native_closure");
  private static final List<String> TARGETS =
      List.of("producer", "multi", "unused", "files", "filtered", "top", "exec_tool");
  private final CompressionServiceImpl compression = new CompressionServiceImpl();
  private final SafeExecutorOwner serializationExecutor =
      new SafeExecutorOwner(Executors.newFixedThreadPool(2));

  @After
  public void stopSerializationExecutor() {
    serializationExecutor.shutdownNow();
    assertThat(serializationExecutor.awaitTermination(Duration.ofSeconds(10))).isTrue();
  }

  @Test
  public void nativeProvidersActionsAndArtifactsRestoreWithoutLiveGraphDependencies()
      throws Exception {
    createFixture();
    assertThat(buildTarget("//native_closure:top").getSuccess()).isTrue();
    var graph = getSkyframeExecutor().getEvaluator().getInMemoryGraph();
    var originals = new LinkedHashMap<ConfiguredTargetKey, RuleConfiguredTargetValue>();
    var graphKeys = new LinkedHashMap<ConfiguredTargetKey, List<ConfiguredTargetKey>>();
    var observedLabels = new LinkedHashSet<String>();
    // Completed-graph instrumentation only. This scan is not an admission/traversal algorithm.
    for (var entry : graph.getDoneValues().entrySet()) {
      if (entry.getKey() instanceof ConfiguredTargetKey key
          && key.getLabel().getPackageIdentifier().equals(PROBE_PACKAGE)
          && TARGETS.contains(key.getLabel().getName())
          && entry.getValue() instanceof RuleConfiguredTargetValue value) {
        ConfiguredTargetKey canonical =
            (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
        assertThat(canonical.getLabel()).isEqualTo(key.getLabel());
        assertThat(canonical.getConfigurationKey())
            .isEqualTo(value.getConfiguredTarget().getConfigurationKey());
        RuleConfiguredTargetValue previous = originals.putIfAbsent(canonical, value);
        if (previous != null) {
          // Transition/trim aliases may point at one native object. Distinct actual configuration
          // identities remain separate entries, even when their labels are the same.
          assertWithMessage("canonical %s, graph alias %s", canonical, key)
              .that(value)
              .isSameInstanceAs(previous);
        }
        graphKeys.computeIfAbsent(canonical, unusedKey -> new ArrayList<>()).add(key);
        observedLabels.add(canonical.getLabel().getName());
        emit(
            "INVENTORY",
            "graph_key=" + key.getCanonicalName(),
            "canonical_key=" + canonical.getCanonicalName(),
            "configuration=" + value.getConfiguredTarget().getConfigurationChecksum(),
            "alias=" + !canonical.equals(key));
      }
    }
    assertThat(observedLabels).containsExactlyElementsIn(TARGETS);
    var keys = new ArrayList<>(originals.keySet());
    keys.sort(Comparator.comparing(ConfiguredTargetKey::getCanonicalName));
    for (ConfiguredTargetKey key : keys) {
      assertThat(graph.getDoneValues().get(key)).isSameInstanceAs(originals.get(key));
      if (key.getLabel().getName().equals("unused")) {
        var unused = originals.get(key);
        assertThat(unused.getActions()).hasSize(1);
        assertThat(graph.getDoneValues()).doesNotContainKey(ActionLookupData.create(key, 0));
        assertThat(unused.getActions().getFirst().getPrimaryOutput().getPath().exists()).isFalse();
      }
    }

    ObjectCodecs codecs = staticCodecs();
    var results = new LinkedHashMap<ConfiguredTargetKey, Observation>();
    var captureNames = new LinkedHashMap<ConfiguredTargetKey, String>();
    for (ConfiguredTargetKey key : keys) {
      String captureName = key.getLabel().getName() + "-" + captureNames.size();
      captureNames.put(key, captureName);
      emit("CAPTURE_IDENTITY", captureName, "canonical_key=" + key.getCanonicalName());
      results.put(key, observe(captureName, originals.get(key), codecs));
    }
    // Emit every attempted target before failing a closure gate, preserving concrete codec gaps.
    for (ConfiguredTargetKey key : keys) {
      String name = captureNames.get(key);
      Observation observation = results.get(key);
      assertWithMessage("%s: %s", name, observation.failure())
          .that(observation.first())
          .isInstanceOf(RuleConfiguredTargetValue.class);
      assertThat(observation.deniedLookups()).isEmpty();
      checkClosure(name, originals.get(key), observation.first());
      checkClosure(name + ":independent-reader", originals.get(key), observation.second());
      assertThat(observation.second()).isNotSameInstanceAs(observation.first());
      // Native graph ownership remains untouched throughout this probe.
      for (ConfiguredTargetKey graphKey : graphKeys.get(key)) {
        assertThat(graph.getDoneValues().get(graphKey)).isSameInstanceAs(originals.get(key));
      }
      if (key.getLabel().getName().equals("unused")) {
        assertThat(observation.first().getActions()).hasSize(1);
        assertThat(graph.getDoneValues()).doesNotContainKey(ActionLookupData.create(key, 0));
      }
    }
    emit(
        "CLOSURE_GATE",
        "PASS",
        "labels=" + observedLabels.size(),
        "configured_identities=" + originals.size(),
        "unused_action_not_executed=true",
        "live_eviction=false",
        "cross_process_validity=false");
  }

  private ObjectCodecs staticCodecs() throws IOException {
    var ruleClasses = runtimeWrapper.getRuntime().getRuleClassProvider();
    // Options are explicit command context, copied rather than borrowed from a graph value/cache.
    BuildOptions targetOptions = getTargetConfigurationFromLastBuildResult().getOptions().clone();
    BuildOptions execOptions =
        getSkyframeExecutor().getEvaluator().getInMemoryGraph().getDoneValues().values().stream()
            .filter(BuildConfigurationValue.class::isInstance)
            .map(BuildConfigurationValue.class::cast)
            .filter(BuildConfigurationValue::isExecConfiguration)
            .map(value -> value.getOptions().clone())
            .findFirst()
            .orElseThrow(() -> new AssertionError("fixture did not create an exec configuration"));
    var platforms =
        new DefaultPlatformConfigurationProvider(
            targetOptions.get(PlatformOptions.class).computeTargetPlatform(),
            targetOptions,
            execOptions);
    ImmutableList<Root> packageRoots =
        ImmutableList.copyOf(getSkyframeExecutor().getPackagePathEntries());
    ArtifactSerializationContext freshArtifacts =
        (execPath, root, owner) -> new SourceArtifact(root, execPath, owner);
    var dependencies =
        ImmutableClassToInstanceMap.builder()
            .put(FileSystem.class, getDirectories().getOutputBase().getFileSystem())
            .put(ArtifactSerializationContext.class, freshArtifacts)
            .put(RuleClassProvider.class, ruleClasses)
            .put(Root.RootCodecDependencies.class, new Root.RootCodecDependencies())
            .put(PackagePathCodecDependencies.class, () -> packageRoots)
            .put(BuildOptions.class, targetOptions)
            .put(PlatformConfigurationProvider.class, platforms)
            .build();
    var registry =
        initializeAnalysisCodecRegistryBuilder(
                ruleClasses,
                makeReferenceConstants(getDirectories(), ruleClasses, getWorkspace().getBaseName()))
            .add(localNestedSetCodec())
            .add(new FullNativeValueCodec())
            .computeChecksum(true)
            .build();
    emit(
        "CONTEXT",
        "dependencies=" + dependencies.keySet(),
        "target_options=" + targetOptions.checksum(),
        "exec_options=" + execOptions.checksum(),
        "registry=" + HexFormat.of().formatHex(registry.getChecksum()),
        "artifact_factory=false",
        "source_artifacts=fresh",
        "skyframe_lookup=explicit_reader_policy",
        "nestedset_codec=NATIVE_AUTOCODEC_LOCAL_TOPOLOGY_NOT_IDENTITY_CANONICALIZATION",
        "outer_codec=TEST_ONLY_FULL_NATIVE_VALUE");
    return new ObjectCodecs(registry, dependencies);
  }

  @Test
  public void exportedProvidersRestoreWithOnlyAnExplicitFreshDefinitionDependency()
      throws Exception {
    createFixture();
    write(
        "exported_closure/defs.bzl",
        """
        SchemaInfo = provider(fields = ["items", "alias"])
        LooseInfo = provider()
        def _exported(ctx):
            items = ctx.attr.dep[DefaultInfo].files
            return [DefaultInfo(files = items), SchemaInfo(items = items, alias = items),
                    LooseInfo(items = items, alias = items, marker = "persisted")]
        exported = rule(implementation = _exported, attrs = {
            "dep": attr.label(default = "//native_closure:producer"),
            "_tool": attr.label(default = "//native_closure:exec_tool", cfg = "exec"),
        })
        """);
    write(
        "exported_closure/BUILD", "load(\":defs.bzl\", \"exported\")", "exported(name = \"leaf\")");
    assertThat(buildTarget("//exported_closure:leaf").getSuccess()).isTrue();
    var key = (ConfiguredTargetKey) getConfiguredTarget("//exported_closure:leaf").getLookupKey();
    var original =
        (RuleConfiguredTargetValue) getSkyframeExecutor().getEvaluator().getExistingValue(key);
    var bzlKey =
        BzlLoadValue.keyForBuild(Label.parseCanonicalUnchecked("//exported_closure:defs.bzl"));
    var originalDefinition =
        (BzlLoadValue) getSkyframeExecutor().getEvaluator().getExistingValue(bzlKey);
    assertThat(originalDefinition).isNotNull();
    var store = new InMemoryFingerprintValueStore();
    var bytes = toBytesMemoizedAndBlocking(staticCodecs(), compression, service(store), original);
    capture("exported-providers", bytes, store);

    // The reader gets newly loaded native definitions. It never gets an original configured
    // target, provider, package, artifact factory, graph supplier or precomputed decoded value.
    getSkyframeExecutor().resetEvaluator();
    assertThat(buildTarget("//exported_closure:leaf").getSuccess()).isTrue();
    var freshDefinition =
        (BzlLoadValue) getSkyframeExecutor().getEvaluator().getExistingValue(bzlKey);
    assertThat(freshDefinition).isNotSameInstanceAs(originalDefinition);
    assertThat(freshDefinition.getTransitiveDigest())
        .isEqualTo(originalDefinition.getTransitiveDigest());
    var reader = staticCodecs();
    var denied = new ArrayList<SkyKey>();
    assertThrows(
        MissingResultException.class,
        () ->
            fromBytesWithSkyframe(
                reader,
                compression,
                service(store),
                required -> {
                  denied.add(required);
                  return null;
                },
                bytes));
    assertThat(ImmutableSet.copyOf(denied)).containsExactly(bzlKey);

    var lookups = new ArrayList<SkyKey>();
    var restored =
        (RuleConfiguredTargetValue)
            fromBytesWithSkyframe(
                reader,
                compression,
                service(store),
                required -> {
                  lookups.add(required);
                  assertThat(required).isEqualTo(bzlKey);
                  return freshDefinition;
                },
                bytes);
    assertThat(ImmutableSet.copyOf(lookups)).containsExactly(bzlKey);
    checkClosure("exported-providers", original, restored);
    var files = restored.getConfiguredTarget().getProvider(FileProvider.class).getFilesToBuild();
    for (String symbol : List.of("SchemaInfo", "LooseInfo")) {
      var providerKey = new StarlarkProvider.Key(bzlKey, symbol);
      var before = (StarlarkInfo) original.getConfiguredTarget().get(providerKey);
      var after = (StarlarkInfo) restored.getConfiguredTarget().get(providerKey);
      assertThat(after).isNotSameInstanceAs(before);
      assertThat(after.getProvider())
          .isSameInstanceAs(freshDefinition.getModule().getGlobal(symbol));
      assertThat(after.getProvider()).isNotSameInstanceAs(before.getProvider());
      var items = ((Depset) after.getValue("items")).getSet();
      assertThat(items).isSameInstanceAs(((Depset) after.getValue("alias")).getSet());
      assertThat(items).isSameInstanceAs(files);
      assertThat(items.toList())
          .containsExactlyElementsIn(((Depset) before.getValue("items")).getSet().toList());
    }
    var loose =
        (StarlarkInfo)
            restored.getConfiguredTarget().get(new StarlarkProvider.Key(bzlKey, "LooseInfo"));
    assertThat(loose.getValue("marker")).isEqualTo("persisted");
    emit(
        "EXPORTED_PROVIDER_DEPENDENCY",
        "PASS",
        "schema_and_schemaless=true",
        "fresh_native_definition=true",
        "explicit_bzl_dependencies=1",
        "denied_without_dependency=true",
        "definition_digest_equal=true",
        "live_eviction=false",
        "cross_process_validity=false");
  }

  /**
   * Uses the existing full local codec instead of the remote owner-required shared-set codec.
   *
   * <p>Native transitive package metadata sets have no owner. Their topology, order, depth and
   * contents can round trip without making independently decoded ownerless sets identity-equal.
   * This deliberately changes only this probe's registry, never the global owner-check switch.
   */
  private static ObjectCodec<?> localNestedSetCodec() throws IOException {
    try {
      // Upstream SerializationRegistrySetupHelpers uses the same lookup for generated codecs:
      // annotation-processor-generated classes are intentionally not visible as Java imports.
      var constructor =
          Class.forName(NestedSet.class.getName() + "_AutoCodec").getDeclaredConstructor();
      constructor.setAccessible(true);
      return (ObjectCodec<?>) constructor.newInstance();
    } catch (ReflectiveOperationException error) {
      throw new IOException("native NestedSet AutoCodec unavailable", error);
    }
  }

  private FingerprintValueService service(InMemoryFingerprintValueStore store) {
    return new FingerprintValueService(
        serializationExecutor,
        store,
        new FingerprintValueCache(FingerprintValueCache.SyncMode.NOT_LINKED),
        FingerprintValueService.NONPROD_FINGERPRINTER);
  }

  private record Observation(
      RuleConfiguredTargetValue first,
      RuleConfiguredTargetValue second,
      List<String> deniedLookups,
      String failure) {}

  private Observation observe(String name, RuleConfiguredTargetValue original, ObjectCodecs codecs)
      throws IOException {
    var store = new InMemoryFingerprintValueStore();
    var denied = new ArrayList<String>();
    ByteString bytes = ByteString.EMPTY;
    RuleConfiguredTargetValue first = null;
    RuleConfiguredTargetValue second = null;
    String failure = "";
    try {
      bytes = toBytesMemoizedAndBlocking(codecs, compression, service(store), original);
      first = decode(codecs, store, bytes, denied);
      second = decode(codecs, store, bytes, denied);
    } catch (Exception error) {
      var chain = new ArrayList<String>();
      for (Throwable cause = error; cause != null; cause = cause.getCause()) {
        chain.add(cause.getClass().getName() + ": " + cause.getMessage());
      }
      failure = String.join(" <- ", chain);
    }
    emit(
        "VALUE",
        name,
        first != null && second != null ? "ROUNDTRIP" : "UNSUPPORTED_OR_FAILED",
        "root_bytes=" + bytes.size(),
        "chunks=" + store.fingerprintToContents.size(),
        "chunk_bytes="
            + store.fingerprintToContents.values().stream().mapToLong(ByteString::size).sum(),
        "denied_lookups=" + denied,
        "failure=" + failure);
    capture(name, bytes, store);
    return new Observation(first, second, List.copyOf(denied), failure);
  }

  private RuleConfiguredTargetValue decode(
      ObjectCodecs codecs,
      InMemoryFingerprintValueStore store,
      ByteString bytes,
      List<String> denied)
      throws Exception {
    return (RuleConfiguredTargetValue)
        fromBytesWithSkyframe(
            codecs,
            compression,
            service(store),
            key -> {
              denied.add(key.getCanonicalName());
              return null;
            },
            bytes);
  }

  private static void checkClosure(
      String name, RuleConfiguredTargetValue original, RuleConfiguredTargetValue restored)
      throws Exception {
    assertThat(restored).isNotNull();
    assertThat(restored).isNotSameInstanceAs(original);
    RuleConfiguredTarget live = original.getConfiguredTarget();
    RuleConfiguredTarget decoded = restored.getConfiguredTarget();
    assertThat(decoded).isNotSameInstanceAs(live);
    assertThat(decoded.getLabel()).isEqualTo(live.getLabel());
    assertThat(decoded.getConfigurationKey()).isEqualTo(live.getConfigurationKey());
    assertThat(decoded.getRuleClassId()).isEqualTo(live.getRuleClassId());
    assertThat(restored.getActions()).isSameInstanceAs(decoded.getActions());
    assertThat(restored.getActions()).hasSize(original.getActions().size());
    if (original.getTransitivePackages() == null) {
      assertThat(restored.getTransitivePackages()).isNull();
    } else {
      assertThat(restored.getTransitivePackages()).isNotNull();
      checkNestedSet(original.getTransitivePackages(), restored.getTransitivePackages());
    }
    var liveProviders = live.getProvidersForMetrics();
    var decodedProviders = decoded.getProvidersForMetrics();
    assertThat(decodedProviders.getProviderCount()).isEqualTo(liveProviders.getProviderCount());
    for (int i = 0; i < liveProviders.getProviderCount(); i++) {
      assertThat(decodedProviders.getProviderKeyAt(i)).isEqualTo(liveProviders.getProviderKeyAt(i));
      assertThat(decodedProviders.getProviderInstanceAt(i).getClass())
          .isEqualTo(liveProviders.getProviderInstanceAt(i).getClass());
    }
    var liveOccurrences = occurrences(live);
    var decodedOccurrences = occurrences(decoded);
    assertThat(decodedOccurrences.keySet()).containsExactlyElementsIn(liveOccurrences.keySet());
    var previous = new ArrayList<String>();
    int aliases = 0;
    for (String location : liveOccurrences.keySet()) {
      Artifact before = liveOccurrences.get(location);
      Artifact after = decodedOccurrences.get(location);
      assertWithMessage(location).that(after).isEqualTo(before);
      assertWithMessage(location).that(after).isNotSameInstanceAs(before);
      assertThat(after.getArtifactOwner()).isEqualTo(before.getArtifactOwner());
      if (before instanceof DerivedArtifact derived) {
        assertThat(((DerivedArtifact) after).getGeneratingActionKey())
            .isEqualTo(derived.getGeneratingActionKey());
      }
      for (String prior : previous) {
        if (before == liveOccurrences.get(prior)) {
          assertWithMessage("alias %s / %s", prior, location)
              .that(after)
              .isSameInstanceAs(decodedOccurrences.get(prior));
          aliases++;
        }
      }
      previous.add(location);
    }
    checkNestedSet(
        live.getProvider(FileProvider.class).getFilesToBuild(),
        decoded.getProvider(FileProvider.class).getFilesToBuild());
    checkNestedSet(
        live.getProvider(FilesToRunProvider.class).getFilesToRun(),
        decoded.getProvider(FilesToRunProvider.class).getFilesToRun());
    for (int i = 0; i < original.getActions().size(); i++) {
      var before = original.getActions().get(i);
      var after = restored.getActions().get(i);
      assertThat(after).isNotSameInstanceAs(before);
      assertThat(after.getClass()).isEqualTo(before.getClass());
      assertThat(after.getMnemonic()).isEqualTo(before.getMnemonic());
      assertThat(after.getOwner().getLabel()).isEqualTo(before.getOwner().getLabel());
      assertThat(after.getOwner().getConfigurationChecksum())
          .isEqualTo(before.getOwner().getConfigurationChecksum());
      assertThat(after.getExecutionInfo()).isEqualTo(before.getExecutionInfo());
      checkNestedSet(before.getInputs(), after.getInputs());
      if (before instanceof SpawnAction spawn) {
        SpawnAction decodedSpawn = (SpawnAction) after;
        assertThat(decodedSpawn.getArguments())
            .containsExactlyElementsIn(spawn.getArguments())
            .inOrder();
        assertThat(decodedSpawn.getEnvironment().getFixedEnv())
            .isEqualTo(spawn.getEnvironment().getFixedEnv());
        assertThat(decodedSpawn.getEnvironment().getInheritedEnv())
            .isEqualTo(spawn.getEnvironment().getInheritedEnv());
        checkNestedSet(spawn.getTools(), decodedSpawn.getTools());
      }
    }
    emit(
        "INVARIANTS",
        name,
        "actions=" + restored.getActions().size(),
        "providers=" + decodedProviders.getProviderCount(),
        "artifact_occurrences=" + decodedOccurrences.size(),
        "preserved_alias_pairs=" + aliases,
        "transitive_packages=" + (restored.getTransitivePackages() != null));
  }

  private static void checkNestedSet(NestedSet<?> before, NestedSet<?> after) {
    assertThat(after.toList()).containsExactlyElementsIn(before.toList()).inOrder();
    assertThat(after.getOrder()).isEqualTo(before.getOrder());
    assertThat(after.getApproxDepth()).isEqualTo(before.getApproxDepth());
    assertThat(after.getOwner()).isEqualTo(before.getOwner());
    assertThat(after.getIndex()).isEqualTo(before.getIndex());
    checkNestedTopology(before.getChildren(), after.getChildren(), new IdentityHashMap<>());
    if (before.getOwner() instanceof SkyKey) {
      assertThat(after).isEqualTo(before);
      assertThat(after.hashCode()).isEqualTo(before.hashCode());
    } else if (before.getOwner() == null && !before.isEmpty() && !before.isSingleton()) {
      // Preserving a local ownerless value is not a proof of cross-page identity canonicalization.
      assertThat(after).isNotEqualTo(before);
    }
  }

  private static void checkNestedTopology(
      Object before, Object after, IdentityHashMap<Object, Object> restoredArrays) {
    if (!(before instanceof Object[] original)) {
      assertThat(after).isEqualTo(before);
      return;
    }
    assertThat(after).isInstanceOf(Object[].class);
    Object[] decoded = (Object[]) after;
    assertThat(decoded).hasLength(original.length);
    if (original.length == 0) {
      return; // Native empty children are serialization constants.
    }
    assertThat(decoded).isNotSameInstanceAs(original);
    Object previous = restoredArrays.putIfAbsent(original, decoded);
    if (previous != null) {
      assertThat(decoded).isSameInstanceAs(previous);
      return;
    }
    for (int i = 0; i < original.length; i++) {
      checkNestedTopology(original[i], decoded[i], restoredArrays);
    }
  }

  private static Map<String, Artifact> occurrences(RuleConfiguredTarget target) {
    var result = new LinkedHashMap<String, Artifact>();
    addOccurrences(
        result, "files", target.getProvider(FileProvider.class).getFilesToBuild().toList());
    var toRun = target.getProvider(FilesToRunProvider.class);
    addOccurrences(result, "run", toRun.getFilesToRun().toList());
    if (toRun.getExecutable() != null) {
      result.put("executable", toRun.getExecutable());
    }
    var runfiles = target.getProvider(RunfilesProvider.class);
    addOccurrences(
        result, "default_runfiles", runfiles.getDefaultRunfiles().getArtifacts().toList());
    addOccurrences(result, "data_runfiles", runfiles.getDataRunfiles().getArtifacts().toList());
    for (int i = 0; i < target.getActions().size(); i++) {
      var action = target.getActions().get(i);
      addOccurrences(result, "action" + i + ".inputs", action.getInputs().toList());
      addOccurrences(result, "action" + i + ".outputs", action.getOutputs());
      if (action instanceof SpawnAction spawn) {
        addOccurrences(result, "action" + i + ".tools", spawn.getTools().toList());
      }
    }
    return result;
  }

  private static void addOccurrences(
      Map<String, Artifact> result, String prefix, Iterable<Artifact> artifacts) {
    int index = 0;
    for (Artifact artifact : artifacts) {
      result.put(prefix + "[" + index++ + "]", artifact);
    }
  }

  /** Test-only full-value envelope; deliberately replaces the reduced remote-analysis wrapper. */
  private static final class FullNativeValueCodec
      extends DeferredObjectCodec<ConfiguredTargetValue> {
    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<ConfiguredTargetValue> getEncodedClass() {
      return ConfiguredTargetValue.class;
    }

    @Override
    public ImmutableSet<Class<? extends ConfiguredTargetValue>> additionalEncodedClasses() {
      return ImmutableSet.of(RuleConfiguredTargetValue.class);
    }

    @Override
    public void serialize(
        SerializationContext context, ConfiguredTargetValue value, CodedOutputStream out)
        throws SerializationException, IOException {
      if (!(value instanceof RuleConfiguredTargetValue)) {
        throw new SerializationException("probe supports only native RuleConfiguredTargetValue");
      }
      context.serialize(value.getConfiguredTarget(), out);
      context.serialize(value.getTransitivePackages(), out);
    }

    @Override
    public DeferredValue<RuleConfiguredTargetValue> deserializeDeferred(
        AsyncDeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      var builder = new FullValueBuilder();
      context.deserialize(
          in, builder, (target, value) -> target.target = (RuleConfiguredTarget) value);
      context.deserialize(in, builder, FullValueBuilder::setPackages);
      return builder;
    }
  }

  private static final class FullValueBuilder
      implements DeferredObjectCodec.DeferredValue<RuleConfiguredTargetValue> {
    private RuleConfiguredTarget target;
    private NestedSet<Package.Metadata> packages;

    @Override
    public RuleConfiguredTargetValue call() {
      return new RuleConfiguredTargetValue(target, packages);
    }

    @SuppressWarnings("unchecked")
    private static void setPackages(FullValueBuilder builder, Object value) {
      builder.packages = (NestedSet<Package.Metadata>) value;
    }
  }

  private static void capture(String name, ByteString root, InMemoryFingerprintValueStore store)
      throws IOException {
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    if (outputs == null) {
      return;
    }
    Path directory = Path.of(outputs, "native-configured-target-records", name);
    Files.createDirectories(directory);
    Files.write(directory.resolve("root.bin"), root.toByteArray());
    for (var chunk : store.fingerprintToContents.entrySet()) {
      Files.write(
          directory.resolve(
              "chunk-" + HexFormat.of().formatHex(chunk.getKey().toByteArray()) + ".bin"),
          chunk.getValue().toByteArray());
    }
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
    String line = "SKYWALKER_NATIVE_CT\t" + String.join("\t", escaped) + "\n";
    System.err.print(line);
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    if (outputs != null) {
      Files.writeString(
          Path.of(outputs, "native-configured-target-observations.tsv"),
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    }
  }

  private void createFixture() throws Exception {
    addOptions("--spawn_strategy=standalone", "--genrule_strategy=standalone");
    write("native_closure/input.txt", "native-source");
    write(
        "native_closure/BUILD",
        """
        genrule(name = "exec_tool", outs = ["tool.sh"], executable = True,
                cmd = "echo '#!/bin/sh' > $@; echo 'exit 0' >> $@; chmod +x $@")
        genrule(name = "producer", srcs = ["input.txt"], tools = [":exec_tool"],
                outs = ["one.out"], cmd = "cat $(location input.txt) > $@")
        genrule(name = "multi", srcs = ["input.txt"], outs = ["left.out", "right.out"],
                cmd = "for out in $(OUTS); do cat $(location input.txt) > $$out; done")
        genrule(name = "unused", srcs = ["input.txt"], outs = ["never.out"],
                cmd = "echo should-not-execute > $@")
        filegroup(name = "files", srcs = [":producer", "input.txt"])
        filegroup(name = "filtered", srcs = [":unused"], output_group = "unrequested")
        filegroup(name = "top", srcs = [":files", ":multi", ":filtered"])
        """);
  }
}
