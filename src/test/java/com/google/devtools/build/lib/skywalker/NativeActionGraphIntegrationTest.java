// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.bazel.rules.BazelRuleClassProvider;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValueOwner;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.GrowthLimits;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Real native action keys/payloads over graph rows; no production graph factory is enabled. */
@RunWith(JUnit4.class)
public final class NativeActionGraphIntegrationTest {
  private static final int PAGE_LIMIT = 65536;
  private static final SerializationLimits KEY_LIMITS =
      new SerializationLimits(100000, 65536, 128, 65536, 100000, 8L << 20);
  private static final ActionLookupData KEY =
      ActionLookupData.create(
          ConfiguredTargetKey.builder()
              .setLabel(Label.parseCanonicalUnchecked("//graph:action"))
              .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of())))
              .build(),
          0);
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final Scratch scratch = new Scratch();
  private ExecutorService io;
  private SqliteCompletionStore store;
  private SkyWalkerActionValuePager pager;
  private NativeActionGraphAdapter adapter;
  private NativeActionGraphCodec codec;
  private DiskBackedProcessableGraph graph;
  private boolean graphClosed;
  private Path payloadDatabase;
  private ArtifactRoot outputRoot;

  @Before
  public void setUp() throws Exception {
    io =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("graph-payload-io").factory());
    payloadDatabase = temporary.getRoot().toPath().resolve("payloads.sqlite");
    store = SqliteCompletionStore.open(payloadDatabase, 2 << 20, 128);
    pager =
        new SkyWalkerActionValuePager(
            store,
            scratch.getFileSystem(),
            io,
            "graph-integration",
            PAGE_LIMIT,
            3L * PAGE_LIMIT + 16384);
    adapter = new NativeActionGraphAdapter(pager);
    codec =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            ImmutableList.of(CoreOptions.class),
            "ab".repeat(32),
            KEY_LIMITS,
            PAGE_LIMIT);
    graph =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("graph.sqlite"),
            codec,
            new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
            new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
            adapter);
    outputRoot =
        ArtifactRoot.asDerivedRoot(
            scratch.resolve("/execroot"), ArtifactRoot.RootType.OUTPUT, "out");
  }

  @After
  public void tearDown() throws Exception {
    try {
      closeGraph();
    } finally {
      pager.close();
      io.shutdown();
      assertThat(io.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
      store.close();
    }
  }

  @Test(timeout = 60000)
  public void equalConfigurationRepresentationsUseTheSameIdentityWithFreshReaders()
      throws Exception {
    var first = encodeAndForgetSharingKey();
    for (WeakReference<?> original : first.originals()) {
      GcFinalization.awaitClear(original);
    }
    ActionLookupData second = sharingKey(false);
    byte[] secondBytes = codec.encodeKey(second, PAGE_LIMIT);
    assertThat(first.bytes()).isNotEqualTo(secondBytes);
    assertThat(first.identity()).isEqualTo(codec.encodeKeyIdentity(second, PAGE_LIMIT));
    var secondOwner = (ConfiguredTargetKey) second.getActionLookupKey();
    assertThat(secondOwner.getConfigurationKey().getOptionsChecksum()).isEqualTo(first.checksum());
    for (int read = 0; read < 3; read++) {
      var reader =
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(
                  scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
              scratch.getFileSystem(),
              ImmutableList.of(CoreOptions.class),
              "ab".repeat(32),
              KEY_LIMITS,
              PAGE_LIMIT);
      var restored = (ActionLookupData) reader.decodeKey(first.bytes());
      assertThat(restored).isEqualTo(second);
      assertThat(reader.encodeKeyIdentity(restored, PAGE_LIMIT)).isEqualTo(first.identity());
      // Native interning selects the live equal configuration, whose memoization topology differs.
      assertThat(reader.encodeKey(restored, PAGE_LIMIT)).isEqualTo(secondBytes);
    }
    assertThat(codec.encodeKeyIdentity(ActionLookupData.create(secondOwner, 8), PAGE_LIMIT))
        .isNotEqualTo(first.identity());
    assertThat(
            codec.encodeKeyIdentity(ActionLookupData.createUnshareable(secondOwner, 7), PAGE_LIMIT))
        .isNotEqualTo(first.identity());
    for (ConfiguredTargetKey different :
        List.of(
            secondOwner.toBuilder()
                .setLabel(Label.parseCanonicalUnchecked("//graph:other"))
                .build(),
            secondOwner.toBuilder()
                .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:other"))
                .build(),
            secondOwner.toBuilder().setShouldApplyRuleTransition(false).build(),
            secondOwner.toBuilder().setConfigurationKey(null).build())) {
      assertThat(ActionLookupData.create(different, 7)).isNotEqualTo(second);
      assertThat(codec.encodeKeyIdentity(ActionLookupData.create(different, 7), PAGE_LIMIT))
          .isNotEqualTo(first.identity());
    }
  }

  @Test(timeout = 60000)
  public void configurationChecksumMismatchIsRejectedBeforeInterning() throws Exception {
    ActionLookupData key = sharingKey(true);
    String checksum =
        ((ConfiguredTargetKey) key.getActionLookupKey()).getConfigurationKey().getOptionsChecksum();
    byte[] bytes = codec.encodeKey(key, PAGE_LIMIT);
    int offset = new String(bytes, StandardCharsets.ISO_8859_1).indexOf(checksum);
    assertThat(offset).isAtLeast(0);
    bytes[offset] = bytes[offset] == '0' ? (byte) '1' : (byte) '0';
    assertThat(assertThrows(IOException.class, () -> codec.decodeKey(bytes)))
        .hasMessageThat()
        .contains("configuration checksum mismatch");
  }

  @Test
  public void finiteOptionsSchemaRejectsUnregisteredFragmentsWithoutGenericFallback()
      throws Exception {
    var key =
        BuildConfigurationKey.create(
            BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=finite-schema"));
    var restricted =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            ImmutableList.of(),
            "ab".repeat(32),
            KEY_LIMITS,
            PAGE_LIMIT);
    assertThrows(IOException.class, () -> restricted.encodeKey(key, PAGE_LIMIT));
    byte[] record = codec.encodeKey(key, PAGE_LIMIT);
    assertThrows(IOException.class, () -> restricted.decodeKey(record));
    assertThat(restricted.formatId()).isNotEqualTo(codec.formatId());
    // A key's equality identity remains its native configuration checksum, independent of schema.
    assertThat(restricted.encodeKeyIdentity(key, PAGE_LIMIT))
        .isEqualTo(codec.encodeKeyIdentity(key, PAGE_LIMIT));
  }

  @Test
  public void optionsRuntimeMismatchAndPriorAutomaticCodecFormatAreRejected() throws Exception {
    byte[] record = codec.encodeKey(KEY, PAGE_LIMIT);
    var otherRuntime =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            ImmutableList.of(CoreOptions.class),
            "cd".repeat(32),
            KEY_LIMITS,
            PAGE_LIMIT);
    assertThrows(IOException.class, () -> otherRuntime.decodeKey(record));
    assertThat(otherRuntime.formatId()).isNotEqualTo(codec.formatId());
    assertThat(codec.formatId().length()).isAtMost(256);
    record[3] = 0x33; // Previous SWA3 envelope; no attempt to interpret its automatic codec body.
    assertThat(assertThrows(IOException.class, () -> codec.decodeKey(record)))
        .hasMessageThat()
        .contains("Unknown native action graph key format");
  }

  @Test
  public void strictOptionsOperationAdmitsEncodingAndInputCopyBeforeDecoding() throws Exception {
    byte[] record = codec.encodeKey(KEY, PAGE_LIMIT);
    var constrained =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            ImmutableList.of(CoreOptions.class),
            "ab".repeat(32),
            new SerializationLimits(100000, 65536, 128, 65536, 100000, 128),
            PAGE_LIMIT);
    assertThrows(IOException.class, () -> constrained.encodeKey(KEY, PAGE_LIMIT));
    assertThrows(IOException.class, () -> constrained.decodeKey(record));
    // Resource limits do not change the encoding identity, and failed operations poison no reader.
    assertThat(constrained.formatId()).isEqualTo(codec.formatId());
    assertThat(codec.decodeKey(record)).isEqualTo(KEY);
    assertThat(codec.encodeKeyIdentity(KEY, PAGE_LIMIT))
        .isEqualTo(constrained.encodeKeyIdentity(KEY, PAGE_LIMIT));
  }

  @Test(timeout = 60000)
  public void allRegisteredNativeOptionFragmentsReconstructAfterOriginalsAreCollected()
      throws Exception {
    EncodedKey encoded = encodeAndForgetAllNativeOptions();
    for (WeakReference<?> original : encoded.originals()) {
      GcFinalization.awaitClear(original);
    }
    var classes = BazelRuleClassProvider.create().getFragmentRegistry().getOptionsClasses();
    assertThat(classes.size()).isGreaterThan(8);
    for (int read = 0; read < 3; read++) {
      var reader =
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(
                  scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
              scratch.getFileSystem(),
              classes,
              "ab".repeat(32),
              KEY_LIMITS,
              PAGE_LIMIT);
      var key = (BuildConfigurationKey) reader.decodeKey(encoded.bytes());
      assertThat(key.getOptionsChecksum()).isEqualTo(encoded.checksum());
      assertThat(key.getOptions().getFragmentClasses()).containsExactlyElementsIn(classes);
      assertThat(key.getOptions().get(CoreOptions.class).getCpu()).isEqualTo("all-native-graph");
      assertThat(reader.encodeKey(key, PAGE_LIMIT)).isEqualTo(encoded.bytes());
    }
  }

  private EncodedKey encodeAndForgetAllNativeOptions() throws Exception {
    var classes = BazelRuleClassProvider.create().getFragmentRegistry().getOptionsClasses();
    BuildOptions options =
        BuildOptions.of(
            classes,
            "--cpu=all-native-graph",
            "--define=key=value",
            "--test_arg=first",
            "--action_env=SET=value",
            "--javacopt=-Xlint",
            "--copt=-O2");
    BuildConfigurationKey key = BuildConfigurationKey.create(options);
    var writer =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
            scratch.getFileSystem(),
            classes,
            "ab".repeat(32),
            KEY_LIMITS,
            PAGE_LIMIT);
    return new EncodedKey(
        writer.encodeKey(key, PAGE_LIMIT),
        options.checksum(),
        List.of(new WeakReference<>(options), new WeakReference<>(key)));
  }

  private record EncodedConfiguredKeys(
      List<byte[]> records,
      List<byte[]> identities,
      List<WeakReference<?>> originals,
      String checksum) {}

  private EncodedConfiguredKeys encodeAndForgetConfiguredKeys() throws Exception {
    BuildOptions options =
        BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=cold-configuration-key")
            .toBuilder()
            .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:mode"), "cold")
            .build();
    BuildConfigurationKey configuration = BuildConfigurationKey.create(options);
    ConfiguredTargetKey target =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:configuration"))
            .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:cold"))
            .setShouldApplyRuleTransition(false)
            .setConfigurationKey(configuration)
            .build();
    return new EncodedConfiguredKeys(
        List.of(codec.encodeKey(configuration, PAGE_LIMIT), codec.encodeKey(target, PAGE_LIMIT)),
        List.of(
            codec.encodeKeyIdentity(configuration, PAGE_LIMIT),
            codec.encodeKeyIdentity(target, PAGE_LIMIT)),
        List.of(
            new WeakReference<>(options),
            new WeakReference<>(configuration),
            new WeakReference<>(target)),
        options.checksum());
  }

  @Test(timeout = 60000)
  public void configurationAndConfiguredTargetKeysReconstructAfterAllOriginalsAreCollected()
      throws Exception {
    EncodedConfiguredKeys encoded = encodeAndForgetConfiguredKeys();
    for (WeakReference<?> original : encoded.originals()) {
      GcFinalization.awaitClear(original);
    }
    for (int read = 0; read < 3; read++) {
      var fresh =
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(
                  scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
              scratch.getFileSystem(),
              ImmutableList.of(CoreOptions.class),
              "ab".repeat(32),
              KEY_LIMITS,
              PAGE_LIMIT);
      var configuration = (BuildConfigurationKey) fresh.decodeKey(encoded.records().get(0));
      var target = (ConfiguredTargetKey) fresh.decodeKey(encoded.records().get(1));
      assertThat(configuration.getOptionsChecksum()).isEqualTo(encoded.checksum());
      assertThat(configuration.getOptions().get(CoreOptions.class).getCpu())
          .isEqualTo("cold-configuration-key");
      assertThat(configuration.getOptions().getStarlarkOptions())
          .containsExactly(Label.parseCanonicalUnchecked("//flags:mode"), "cold");
      assertThat(target.getConfigurationKey()).isEqualTo(configuration);
      assertThat(target.getLabel())
          .isEqualTo(Label.parseCanonicalUnchecked("//graph:configuration"));
      assertThat(target.getExecutionPlatformLabel())
          .isEqualTo(Label.parseCanonicalUnchecked("//platform:cold"));
      assertThat(target.shouldApplyRuleTransition()).isFalse();
      List<SkyKey> keys = List.of(configuration, target);
      for (int i = 0; i < keys.size(); i++) {
        assertThat(fresh.encodeKeyIdentity(keys.get(i), PAGE_LIMIT))
            .isEqualTo(encoded.identities().get(i));
        byte[] corrupt = encoded.records().get(i).clone();
        int offset = new String(corrupt, StandardCharsets.ISO_8859_1).indexOf(encoded.checksum());
        assertThat(offset).isAtLeast(0);
        corrupt[offset] = corrupt[offset] == '0' ? (byte) '1' : (byte) '0';
        assertThrows(IOException.class, () -> fresh.decodeKey(corrupt));
      }
      assertThat(encoded.identities().get(0)).isNotEqualTo(encoded.identities().get(1));
      assertThat(fresh.encodeKeyIdentity(ActionLookupData.create(target, 0), PAGE_LIMIT))
          .isNotEqualTo(encoded.identities().get(1));
    }
  }

  @Test
  public void configuredTargetKeyIdentityPreservesNullConfigurationAndEveryNativeIdentityField()
      throws Exception {
    ConfiguredTargetKey base =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:configuration"))
            .setConfigurationKey(BuildConfigurationKey.create(BuildOptions.of(ImmutableMap.of())))
            .build();
    List<ConfiguredTargetKey> keys =
        List.of(
            base,
            base.toBuilder().setConfigurationKey(null).build(),
            base.toBuilder()
                .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:other"))
                .build(),
            base.toBuilder().setShouldApplyRuleTransition(false).build(),
            base.toBuilder().setLabel(Label.parseCanonicalUnchecked("//graph:other")).build());
    for (int i = 0; i < keys.size(); i++) {
      ConfiguredTargetKey key = keys.get(i);
      assertThat(codec.decodeKey(codec.encodeKey(key, PAGE_LIMIT))).isEqualTo(key);
      for (int j = i + 1; j < keys.size(); j++) {
        assertThat(key).isNotEqualTo(keys.get(j));
        assertThat(codec.encodeKeyIdentity(key, PAGE_LIMIT))
            .isNotEqualTo(codec.encodeKeyIdentity(keys.get(j), PAGE_LIMIT));
      }
    }
    ConfiguredTargetKey noConfiguration = base.toBuilder().setConfigurationKey(null).build();
    for (SkyKey key : List.of(noConfiguration, ActionLookupData.create(noConfiguration, 0))) {
      byte[] invalid = codec.encodeKey(key, PAGE_LIMIT);
      invalid[invalid.length - 2] = 0; // Final transition flag without a configuration is invalid.
      assertThat(assertThrows(IOException.class, () -> codec.decodeKey(invalid)))
          .hasMessageThat()
          .contains("requires a configuration");
    }
  }

  @Test(timeout = 60000)
  public void nullEmptyAndPopulatedConfigurationsRoundTripWithFreshReaders() throws Exception {
    List<BuildOptions> options = new ArrayList<>();
    options.add(null);
    options.add(BuildOptions.of(ImmutableMap.of()));
    options.add(BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=native-only"));
    options.add(
        BuildOptions.of(
            ImmutableMap.of(
                Label.parseCanonicalUnchecked("//flags:empty"),
                ImmutableList.of(),
                Label.parseCanonicalUnchecked("//flags:mode"),
                "starlark-only")));
    options.add(
        BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=mixed").toBuilder()
            .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:empty"), ImmutableList.of())
            .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:mode"), "mixed")
            .build());
    for (BuildOptions original : options) {
      var target =
          ConfiguredTargetKey.builder().setLabel(Label.parseCanonicalUnchecked("//graph:config"));
      if (original != null) {
        target.setConfigurationKey(BuildConfigurationKey.create(original));
      }
      ActionLookupData key = ActionLookupData.create(target.build(), 3);
      byte[] bytes = codec.encodeKey(key, PAGE_LIMIT);
      for (int read = 0; read < 3; read++) {
        var freshCodec =
            new NativeActionGraphCodec(
                new NativeGraphMetadataCodec(
                    scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
                scratch.getFileSystem(),
                ImmutableList.of(CoreOptions.class),
                "ab".repeat(32),
                KEY_LIMITS,
                PAGE_LIMIT);
        var restored = (ActionLookupData) freshCodec.decodeKey(bytes);
        assertThat(restored).isEqualTo(key);
        var configuration =
            ((ConfiguredTargetKey) restored.getActionLookupKey()).getConfigurationKey();
        if (original == null) {
          assertThat(configuration).isNull();
        } else {
          assertThat(configuration.getOptions()).isEqualTo(original);
          assertThat(configuration.getOptions().getStarlarkOptions())
              .isEqualTo(original.getStarlarkOptions());
          assertThat(configuration.getOptions().getNativeOptions())
              .containsExactlyElementsIn(original.getNativeOptions());
        }
        assertThat(freshCodec.encodeKey(restored, PAGE_LIMIT)).isEqualTo(bytes);
      }
    }
  }

  @Test(timeout = 60000)
  public void configuredKeysRoundTripFullOptionsWithoutAProcessLocalOptionCache() throws Exception {
    for (boolean shareable : List.of(false, true)) {
      EncodedKey encoded = encodeAndForgetKey(shareable);
      for (WeakReference<?> original : encoded.originals()) {
        GcFinalization.awaitClear(original);
      }
      byte[] bytes = encoded.bytes();
      var secondCodec =
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(
                  scratch.getFileSystem(), pager.runtimeEpoch(), PAGE_LIMIT),
              scratch.getFileSystem(),
              ImmutableList.of(CoreOptions.class),
              "ab".repeat(32),
              KEY_LIMITS,
              PAGE_LIMIT);
      var restored = (ActionLookupData) secondCodec.decodeKey(bytes);
      assertThat(restored.getActionIndex()).isEqualTo(7);
      assertThat(restored.valueIsShareable()).isEqualTo(shareable);
      var target = (ConfiguredTargetKey) restored.getActionLookupKey();
      assertThat(target.getLabel()).isEqualTo(Label.parseCanonicalUnchecked("//graph:full"));
      assertThat(target.getExecutionPlatformLabel())
          .isEqualTo(Label.parseCanonicalUnchecked("//platform:host"));
      assertThat(target.shouldApplyRuleTransition()).isFalse();
      assertThat(target.getConfigurationKey().getOptionsChecksum()).isEqualTo(encoded.checksum());
      assertThat(target.getConfigurationKey().getOptions().get(CoreOptions.class)).isNotNull();
      assertThat(target.getConfigurationKey().getOptions().getStarlarkOptions())
          .containsExactly(Label.parseCanonicalUnchecked("//flags:mode"), "full");
      assertThat(secondCodec.encodeKey(restored, PAGE_LIMIT)).isEqualTo(bytes);
      assertThrows(
          IOException.class, () -> secondCodec.decodeKey(Arrays.copyOf(bytes, bytes.length + 1)));
      assertThrows(IOException.class, () -> codec.encodeKey(restored, 32));
    }
  }

  @Test(timeout = 60000)
  public void samePagerRejectsDifferentDatabaseAcrossAdaptersAndAllowsReopen() throws Exception {
    IOException rejected =
        assertThrows(
            IOException.class,
            () ->
                new DiskBackedProcessableGraph(
                    temporary.getRoot().toPath().resolve("other-graph.sqlite"),
                    codec,
                    new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
                    new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
                    new NativeActionGraphAdapter(pager)));
    assertThat(rejected)
        .hasCauseThat()
        .hasMessageThat()
        .contains("already bound to another graph database");

    for (WeakReference<?> original : publishAndForget(1)) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    closeGraph();
    assertThat(ownerCount()).isEqualTo(1);
    graph =
        new DiskBackedProcessableGraph(
            temporary.getRoot().toPath().resolve("graph.sqlite"),
            codec,
            new Limits(8 << 20, PAGE_LIMIT, PAGE_LIMIT),
            new GrowthLimits(4, 4, 4, 4, 4, PAGE_LIMIT * 4L),
            new NativeActionGraphAdapter(pager));
    graphClosed = false;
    assertThat(graph.get(null, Reason.OTHER, KEY).isDone()).isTrue();
    graph.remove(KEY);
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void committedNativeGraphRowSurvivesOriginalHandleAndPayloadCollection() throws Exception {
    List<WeakReference<?>> originals = publishAndForget(2);
    for (WeakReference<?> original : originals) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    assertThat(graph.snapshot().activeDelegates()).isEqualTo(0);
    assertThat(ownerCount()).isEqualTo(1);
    NodeEntry restoredEntry = graph.get(null, Reason.OTHER, KEY);
    var reference = (SkyValueReference) restoredEntry.getValueMaybeWithMetadataNonBlocking();
    reference.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = reference.acquireResident()) {
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
      ((AutoCloseable) reference).close();
      graph.remove(KEY);
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(ownerCount()).isEqualTo(0);
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
    io.submit(() -> {}).get(30, TimeUnit.SECONDS);
  }

  @Test(timeout = 60000)
  public void delayedRestorePrecedesDeletionAndReplacementKeepsTheOldReaderAlive()
      throws Exception {
    for (WeakReference<?> original : publishAndForget(1)) {
      GcFinalization.awaitClear(original);
    }
    GcFinalization.awaitDone(() -> store.pinCountForTesting() == 0);
    var entered = new CountDownLatch(1);
    var allow = new CountDownLatch(1);
    var blocker =
        io.submit(
            () -> {
              entered.countDown();
              assertThat(allow.await(30, TimeUnit.SECONDS)).isTrue();
              return null;
            });
    assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
    SkyValueReference old;
    SkyValueReference.ReadScope reader;
    NodeEntry replacement;
    var nextHandle = pager.register(KEY, value(KEY, 2));
    com.google.common.util.concurrent.ListenableFuture<DiskBackedProcessableGraph.PreparedValue>
        next;
    try {
      old =
          (SkyValueReference)
              graph.get(null, Reason.OTHER, KEY).getValueMaybeWithMetadataNonBlocking();
      reader = old.openReadScope();
      assertThat(reader.acquireResident()).isNull();
      graph.remove(KEY);
      assertThrows(SkyValueReference.UnavailableException.class, old::openReadScope);
      replacement = start(KEY);
      next = graph.prepareExternalValue(KEY, nextHandle);
      assertThat(next.isDone()).isFalse();
      // The durable owner cannot disappear before the dispatcher acquires its independent pin.
      assertThat(ownerCount()).isEqualTo(1);
    } finally {
      allow.countDown();
    }
    blocker.get(30, TimeUnit.SECONDS);
    replacement.setValue(next.get(30, TimeUnit.SECONDS), IntVersion.of(2), null);
    reader.requestResident().get(30, TimeUnit.SECONDS);
    ListenableFuture<Void> retired;
    try (var lease = reader.acquireResident()) {
      retired = reader.closeAsync();
      assertThat(retired.isDone()).isFalse();
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(lease.value()).isEqualTo(value(KEY, 1));
      assertThat(ownerCount()).isEqualTo(1);
      assertThat(replacement.getVersion()).isEqualTo(IntVersion.of(2));
      assertThat(store.collectGarbage()).isEqualTo(0);
    }
    retired.get(30, TimeUnit.SECONDS);
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    nextHandle.close();
    assertThat(ownerCount()).isEqualTo(1);
  }

  @Test(timeout = 120000)
  public void oneDescriptorSupports1024ScopedReadsWithTwoLiveReadersWithoutGc() throws Exception {
    var entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    entry.setValue(
        graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS), IntVersion.of(1), null);
    handle.close();
    var descriptor = (SkyValueReference) entry.getValueMaybeWithMetadataNonBlocking();
    assertThat(descriptor.usesReadScopes()).isTrue();
    assertThat(graph.restorationOwnerCountForTesting()).isEqualTo(0);
    assertThat(store.pinCountForTesting()).isEqualTo(0);
    for (int pair = 0; pair < 512; pair++) {
      var first = descriptor.openReadScope();
      var second = descriptor.openReadScope();
      first.requestResident().get(30, TimeUnit.SECONDS);
      second.requestResident().get(30, TimeUnit.SECONDS);
      assertThat(graph.restorationOwnerCountForTesting()).isEqualTo(2);
      assertThat(store.pinCountForTesting()).isEqualTo(2);
      var firstLease = first.acquireResident();
      try (var secondLease = second.acquireResident()) {
        var firstClosed = first.closeAsync();
        assertThat(firstClosed.isDone()).isFalse();
        assertThat(firstLease.value()).isEqualTo(value(KEY, 1));
        firstLease.close();
        firstClosed.get(30, TimeUnit.SECONDS);
        assertThat(secondLease.value()).isEqualTo(value(KEY, 1));
        assertThat(store.pinCountForTesting()).isEqualTo(1);
      }
      second.closeAsync().get(30, TimeUnit.SECONDS);
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(graph.restorationOwnerCountForTesting()).isEqualTo(0);
      assertThat(store.pinCountForTesting()).isEqualTo(0);
    }
    ((AutoCloseable) descriptor).close();
    assertThrows(SkyValueReference.UnavailableException.class, descriptor::openReadScope);
    assertThat(ownerCount()).isEqualTo(1);
  }

  @Test(timeout = 60000)
  public void cancelledPreparationReleasesDurableOwnerWithoutPublishingRow() throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    handle.durableReady().get(30, TimeUnit.SECONDS);
    CountDownLatch workerStarted = new CountDownLatch(1);
    CountDownLatch releaseWorker = new CountDownLatch(1);
    io.execute(
        () -> {
          workerStarted.countDown();
          try {
            releaseWorker.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    assertThat(workerStarted.await(30, TimeUnit.SECONDS)).isTrue();
    try {
      var prepare = graph.prepareExternalValue(KEY, handle);
      assertThat(prepare.cancel(false)).isTrue();
      releaseWorker.countDown();
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      assertThat(ownerCount()).isEqualTo(0);
      assertThat(entry.isDone()).isFalse();
      assertThat(handle.tryEvict()).isFalse();
      graph.remove(KEY);
    } finally {
      releaseWorker.countDown();
    }
  }

  @Test(timeout = 60000)
  public void ambiguousPayloadOwnerCommitFailureIsDiscardedWithoutGraphPublication()
      throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    handle.durableReady().get(30, TimeUnit.SECONDS);
    store.setGraphOwnerCommitHookForTesting(
        point -> {
          if (point == SqliteCompletionStore.GraphOwnerCommitPoint.AFTER_COMMIT) {
            throw new IllegalStateException("injected ambiguous payload owner commit");
          }
        });
    var prepare = graph.prepareExternalValue(KEY, handle);
    assertThrows(ExecutionException.class, () -> prepare.get(30, TimeUnit.SECONDS));
    graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
    assertThat(entry.isDone()).isFalse();
    assertThat(handle.tryEvict()).isFalse();
    graph.remove(KEY);
  }

  @Test(timeout = 60000)
  public void adapterRejectsWrongDescriptorIdentityAndDelayedOldDiscardKeepsReplacement()
      throws Exception {
    var old = pager.register(KEY, value(KEY, 1));
    old.durableReady().get(30, TimeUnit.SECONDS);
    var oldOwner = new ExternalValueOwner(pager.runtimeEpoch(), 100, 1);
    byte[] oldBytes = adapter.retain(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    var replacement = pager.register(KEY, value(KEY, 2));
    replacement.durableReady().get(30, TimeUnit.SECONDS);
    var newOwner = new ExternalValueOwner(pager.runtimeEpoch(), 100, 2);
    byte[] newBytes = adapter.retain(KEY, newOwner, replacement).get(30, TimeUnit.SECONDS);
    adapter.published(KEY, oldOwner, old);
    assertThat(pager.find(KEY)).isSameInstanceAs(replacement);
    adapter.discard(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    adapter.discard(KEY, oldOwner, old).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(1);
    assertThrows(
        ExecutionException.class,
        () -> adapter.restore(KEY, oldOwner, newBytes).get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () ->
            adapter
                .restore(KEY, new ExternalValueOwner(UUID.randomUUID(), 100, 2), newBytes)
                .get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () ->
            adapter
                .restore(KEY, newOwner, Arrays.copyOf(newBytes, newBytes.length + 1))
                .get(30, TimeUnit.SECONDS));
    assertThrows(
        ExecutionException.class,
        () -> adapter.restore(KEY, oldOwner, oldBytes).get(30, TimeUnit.SECONDS));
    var restored = adapter.restore(KEY, newOwner, newBytes).get(30, TimeUnit.SECONDS);
    restored.requestResident().get(30, TimeUnit.SECONDS);
    try (var lease = restored.acquireResident()) {
      assertThat(lease.value()).isEqualTo(value(KEY, 2));
    }
    ((AutoCloseable) restored).close();
    adapter.release(newOwner, newBytes).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(0);
  }

  @Test(timeout = 60000)
  public void nativeGraphRowFailureBeforeCommitRetiresPayloadOwnershipOnClose() throws Exception {
    assertRowFailureRetiresOwnership(DiskBackedProcessableGraph.ExternalCommitPoint.BEFORE_COMMIT);
  }

  @Test(timeout = 60000)
  public void nativeGraphRowFailureAfterCommitRetiresPayloadOwnershipOnClose() throws Exception {
    assertRowFailureRetiresOwnership(DiskBackedProcessableGraph.ExternalCommitPoint.AFTER_COMMIT);
  }

  private void assertRowFailureRetiresOwnership(
      DiskBackedProcessableGraph.ExternalCommitPoint point) throws Exception {
    NodeEntry entry = start(KEY);
    var handle = pager.register(KEY, value(KEY, 1));
    var prepared = graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS);
    graph.setExternalCommitHookForTesting(
        reached -> {
          if (reached == point) {
            throw new IllegalStateException("injected native external row commit " + point);
          }
        });
    Exception failure =
        assertThrows(Exception.class, () -> entry.setValue(prepared, IntVersion.of(1), null));
    StringBuilder diagnosis = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      diagnosis.append(cause).append('\n');
    }
    assertThat(diagnosis.toString()).contains("injected native external row commit " + point);
    assertThat(handle.tryEvict()).isFalse();
    closeGraph();
    assertThat(ownerCount()).isEqualTo(0);
  }

  private List<WeakReference<?>> publishAndForget(int outputs) throws Exception {
    NodeEntry entry = start(KEY);
    var value = value(KEY, outputs);
    var handle = pager.register(KEY, value);
    var prepared = graph.prepareExternalValue(KEY, handle).get(30, TimeUnit.SECONDS);
    assertThat(ownerCount()).isEqualTo(1);
    assertThat(entry.isDone()).isFalse();
    assertThat(handle.tryEvict()).isFalse();
    entry.setValue(prepared, IntVersion.of(1), null);
    assertThat(entry.isDone()).isTrue();
    assertThat(pager.find(KEY)).isNull();
    var weak = new ArrayList<WeakReference<?>>();
    weak.add(new WeakReference<>(value));
    weak.add(new WeakReference<>(handle));
    weak.add(new WeakReference<>(prepared));
    for (var artifact : value.getAllFileValues().keySet()) {
      weak.add(new WeakReference<>(artifact));
    }
    return weak;
  }

  private NodeEntry start(ActionLookupData key) throws Exception {
    NodeEntry entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    assertThat(entry.addReverseDepAndCheckIfDone(null))
        .isEqualTo(NodeEntry.DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    return entry;
  }

  private ActionExecutionValue value(ActionLookupData key, int count) {
    var values = ImmutableMap.<Artifact, FileArtifactValue>builder();
    for (int i = 0; i < count; i++) {
      var artifact =
          DerivedArtifact.create(
              outputRoot,
              outputRoot.getExecPath().getRelative("file" + i),
              key.getActionLookupKey());
      artifact.setGeneratingActionKey(key);
      values.put(
          artifact,
          FileArtifactValue.createForNormalFile(new byte[] {(byte) i, 2, 3}, null, 20 + i));
    }
    return ActionExecutionValue.create(
        values.buildOrThrow(),
        ImmutableMap.of(),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private int ownerCount() {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + payloadDatabase);
        var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT count(*) FROM graph_owners")) {
      assertThat(result.next()).isTrue();
      return result.getInt(1);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private void closeGraph() throws Exception {
    if (graphClosed) {
      return;
    }
    for (int attempt = 0; attempt < 3; attempt++) {
      graph.whenExternalOperationsComplete().get(30, TimeUnit.SECONDS);
      try {
        graph.close();
        graphClosed = true;
        return;
      } catch (IOException pending) {
        if (!pending.getMessage().contains("External graph cleanup is pending")) {
          throw pending;
        }
      }
    }
    throw new AssertionError("Graph cleanup did not finish after its operation fence");
  }

  private record EncodedKey(byte[] bytes, String checksum, List<WeakReference<?>> originals) {}

  private record EncodedRepresentative(
      byte[] bytes, byte[] identity, String checksum, List<WeakReference<?>> originals) {}

  private EncodedRepresentative encodeAndForgetSharingKey() throws Exception {
    ActionLookupData key = sharingKey(true);
    var target = (ConfiguredTargetKey) key.getActionLookupKey();
    var configuration = target.getConfigurationKey();
    return new EncodedRepresentative(
        codec.encodeKey(key, PAGE_LIMIT),
        codec.encodeKeyIdentity(key, PAGE_LIMIT),
        configuration.getOptionsChecksum(),
        List.of(
            new WeakReference<>(key),
            new WeakReference<>(target),
            new WeakReference<>(configuration)));
  }

  private static ActionLookupData sharingKey(boolean shared) {
    ImmutableList<String> first = ImmutableList.of("same-value");
    ImmutableList<String> second = shared ? first : ImmutableList.of("same-value");
    BuildOptions options =
        BuildOptions.of(
            ImmutableMap.of(
                Label.parseCanonicalUnchecked("//flags:first"), first,
                Label.parseCanonicalUnchecked("//flags:second"), second));
    return ActionLookupData.create(
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:sharing"))
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .build(),
        7);
  }

  private EncodedKey encodeAndForgetKey(boolean shareable) throws Exception {
    var options =
        BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=bridge-test-" + shareable)
            .toBuilder()
            .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:mode"), "full")
            .build();
    var target =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:full"))
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .setExecutionPlatformLabel(Label.parseCanonicalUnchecked("//platform:host"))
            .setShouldApplyRuleTransition(false)
            .build();
    var key =
        shareable
            ? ActionLookupData.create(target, 7)
            : ActionLookupData.createUnshareable(target, 7);
    return new EncodedKey(
        codec.encodeKey(key, PAGE_LIMIT),
        options.checksum(),
        List.of(
            new WeakReference<>(key),
            new WeakReference<>(target),
            new WeakReference<>(options),
            new WeakReference<>(options.get(CoreOptions.class))));
  }
}
