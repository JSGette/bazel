// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.actions.FileValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.ServerDirectories;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.packages.BuildFileName;
import com.google.devtools.build.lib.pkgcache.PathPackageLocator;
import com.google.devtools.build.lib.server.FailureDetails.Execution;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.skyframe.ArtifactFunction;
import com.google.devtools.build.lib.skyframe.ArtifactFunction.MissingArtifactValue;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.ExternalFilesHelper;
import com.google.devtools.build.lib.skyframe.FileFunction;
import com.google.devtools.build.lib.skyframe.FileStateFunction;
import com.google.devtools.build.lib.skyframe.MetadataConsumerForMetrics;
import com.google.devtools.build.lib.skyframe.SkyFunctions;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.EmittedEventState;
import com.google.devtools.build.skyframe.EvaluationContext;
import com.google.devtools.build.skyframe.EvaluationProgressReceiver;
import com.google.devtools.build.skyframe.EventFilter;
import com.google.devtools.build.skyframe.GraphInconsistencyReceiver;
import com.google.devtools.build.skyframe.InMemoryGraph;
import com.google.devtools.build.skyframe.InMemoryMemoizingEvaluator;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.MemoizingEvaluator;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.ProcessableGraph;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import com.google.devtools.build.skyframe.SequencedRecordingDifferencer;
import com.google.devtools.build.skyframe.SkyFunction;
import com.google.devtools.build.skyframe.SkyFunctionException;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Source identity/diagnostics and real native artifact evaluation over cold disk graph rows. */
@RunWith(JUnit4.class)
public final class NativeArtifactGraphCodecTest {
  private static final int LIMIT = 65536;
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final InMemoryFileSystem fs = new InMemoryFileSystem(DigestHashFunction.SHA256);
  private final Root root = Root.fromPath(fs.getPath("/workspace"));
  private final NativeArtifactGraphCodec codec =
      new NativeArtifactGraphCodec(
          new NativeActionGraphCodec(
              new NativeGraphMetadataCodec(fs, UUID.randomUUID(), LIMIT),
              fs,
              List.of(CoreOptions.class),
              "ab".repeat(32),
              new SerializationLimits(100000, 65536, 128, 65536, 100000, 8L << 20),
              LIMIT),
          fs,
          LIMIT);

  @Test
  public void configuredOwnerMayInternToAnEqualDifferentOptionRepresentation() throws Exception {
    EncodedOwner first = encodeAndForgetSharedOwner();
    for (WeakReference<?> original : first.originals()) {
      GcFinalization.awaitClear(original);
    }
    ConfiguredTargetKey liveOwner = sharingOwner(false);
    SourceArtifact live = source("p/sharing", liveOwner);
    byte[] second = codec.encodeKey(live, LIMIT);
    assertThat(second).isNotEqualTo(first.bytes());
    for (int read = 0; read < 3; read++) {
      SourceArtifact restored = (SourceArtifact) codec.decodeKey(first.bytes());
      assertThat(restored).isEqualTo(live);
      assertThat(restored.getArtifactOwner()).isEqualTo(liveOwner);
      assertThat(codec.encodeKeyIdentity(restored, LIMIT))
          .isEqualTo(codec.encodeKeyIdentity(live, LIMIT));
      assertThat(codec.encodeKey(restored, LIMIT)).isEqualTo(second);
    }
  }

  private record EncodedOwner(byte[] bytes, List<WeakReference<?>> originals) {}

  private EncodedOwner encodeAndForgetSharedOwner() throws Exception {
    ConfiguredTargetKey owner = sharingOwner(true);
    SourceArtifact source = source("p/sharing", owner);
    return new EncodedOwner(
        codec.encodeKey(source, LIMIT),
        List.of(
            new WeakReference<>(source),
            new WeakReference<>(owner),
            new WeakReference<>(owner.getConfigurationKey())));
  }

  private static ConfiguredTargetKey sharingOwner(boolean shared) {
    ImmutableList<String> first = ImmutableList.of("same-source-value");
    ImmutableList<String> second = shared ? first : ImmutableList.of("same-source-value");
    BuildOptions options =
        BuildOptions.of(
            ImmutableMap.of(
                Label.parseCanonicalUnchecked("//flags:first"), first,
                Label.parseCanonicalUnchecked("//flags:second"), second));
    return ConfiguredTargetKey.builder()
        .setLabel(Label.parseCanonicalUnchecked("//p:sharing"))
        .setConfigurationKey(BuildConfigurationKey.create(options))
        .build();
  }

  @Test
  public void equalSourceIdentitiesPreserveDistinctOwnersInFullRecords() throws Exception {
    var first = source("p/input", owner("//p:input", "one"));
    var second = source("p/input", owner("//p:input", "two"));
    var discovered = source("p/input", ArtifactOwner.NULL_OWNER);
    assertThat(first).isEqualTo(second);
    assertThat(first).isEqualTo(discovered);
    assertThat(first.getArtifactOwner()).isNotEqualTo(second.getArtifactOwner());
    assertThat(codec.encodeKeyIdentity(first, LIMIT))
        .isEqualTo(codec.encodeKeyIdentity(second, LIMIT));
    assertThat(codec.encodeKeyIdentity(first, LIMIT))
        .isEqualTo(codec.encodeKeyIdentity(discovered, LIMIT));
    assertThat(codec.encodeKey(first, LIMIT)).isNotEqualTo(codec.encodeKey(second, LIMIT));
    for (SourceArtifact original : List.of(first, second, discovered)) {
      var restored = (SourceArtifact) codec.decodeKey(codec.encodeKey(original, LIMIT));
      assertThat(restored).isEqualTo(original);
      assertThat(restored.getArtifactOwner()).isEqualTo(original.getArtifactOwner());
      assertThat(restored.getOwnerLabel()).isEqualTo(original.getOwnerLabel());
    }
  }

  @Test
  public void sourceRootKindAbsolutePathsAndExternalRepositoryRemainExact() throws Exception {
    var externalRoot = Root.fromPath(fs.getPath("/output/external/repo"));
    for (SourceArtifact source :
        List.of(
            source("p/ß-文件", ArtifactOwner.NULL_OWNER),
            source("p/\uD83D\uDE00", ArtifactOwner.NULL_OWNER),
            new SourceArtifact(
                ArtifactRoot.asExternalSourceRoot(externalRoot),
                PathFragment.create("external/repo/p/input"),
                owner("@@repo//p:input", "external")),
            new SourceArtifact(
                ArtifactRoot.asSourceRoot(Root.absoluteRoot(fs)),
                PathFragment.create("/usr/include/input"),
                ArtifactOwner.NULL_OWNER))) {
      var restored = (SourceArtifact) codec.decodeKey(codec.encodeKey(source, LIMIT));
      assertThat(restored).isEqualTo(source);
      assertThat(restored.getPath()).isEqualTo(source.getPath());
      assertThat(restored.getRoot().getRootType()).isEqualTo(source.getRoot().getRootType());
    }
    var path = PathFragment.create("external/repo/p/input");
    assertThat(
            codec.encodeKeyIdentity(
                new SourceArtifact(
                    ArtifactRoot.asSourceRoot(externalRoot), path, ArtifactOwner.NULL_OWNER),
                LIMIT))
        .isNotEqualTo(
            codec.encodeKeyIdentity(
                new SourceArtifact(
                    ArtifactRoot.asExternalSourceRoot(externalRoot),
                    path,
                    ArtifactOwner.NULL_OWNER),
                LIMIT));
  }

  @Test
  public void malformedUtf16CannotCollideInSourcePathsOrConfiguredOwnerLabels() throws Exception {
    for (String surrogate : List.of("\uD800", "\uDC00")) {
      var path = source("p/bad" + surrogate, ArtifactOwner.NULL_OWNER);
      assertThrows(IOException.class, () -> codec.encodeKey(path, LIMIT));
      assertThrows(IOException.class, () -> codec.encodeKeyIdentity(path, LIMIT));
      var malformedOwner =
          ConfiguredTargetKey.builder()
              .setLabel(
                  Label.createUnvalidated(
                      PackageIdentifier.createInMainRepo("p"), "bad" + surrogate))
              .build();
      assertThrows(
          IOException.class, () -> codec.encodeKey(source("p/input", malformedOwner), LIMIT));
    }
    for (SourceArtifact malformed :
        List.of(
            source("../escape", ArtifactOwner.NULL_OWNER),
            source("/absolute", ArtifactOwner.NULL_OWNER),
            new SourceArtifact(
                ArtifactRoot.asExternalSourceRoot(
                    Root.fromPath(fs.getPath("/output/external/repo"))),
                PathFragment.create("short"),
                ArtifactOwner.NULL_OWNER))) {
      assertThrows(IOException.class, () -> codec.encodeKey(malformed, LIMIT));
      assertThrows(IOException.class, () -> codec.encodeKeyIdentity(malformed, LIMIT));
    }
  }

  @Test
  public void regularMetadataPreservesImmutableProxyAndNeverReadsFilesystem() throws Exception {
    var proxy = new FileContentsProxy(123, 456, 789);
    for (FileArtifactValue original :
        List.of(
            FileArtifactValue.createForNormalFile(new byte[] {1, 2, 3}, null, 7),
            FileArtifactValue.createForNormalFile(new byte[] {4, 5, 6}, proxy, 9))) {
      var restored = (FileArtifactValue) codec.decodeValue(codec.encodeValue(original, LIMIT));
      assertThat(restored).isEqualTo(original);
      assertThat(restored.getClass()).isSameInstanceAs(original.getClass());
      restored.setContentsProxy(new FileContentsProxy(0, 0, 0));
      assertThat(restored.getContentsProxy()).isEqualTo(original.getContentsProxy());
      assertThat(restored.couldBeModifiedSince(original)).isFalse();
      assertThat(restored.getDigest()).isNotSameInstanceAs(original.getDigest());
    }
  }

  @Test
  public void directoryObservationsPreserveNativeTypesAndFingerprintsWithoutFilesystemReads()
      throws Exception {
    for (FileArtifactValue original :
        List.of(
            FileArtifactValue.createForDirectoryWithMtime(-123),
            FileArtifactValue.createForDirectoryWithMtime(Long.MAX_VALUE),
            FileArtifactValue.createForDirectoryWithHash(new byte[] {1, 2, 3}))) {
      var restored = (FileArtifactValue) codec.decodeValue(codec.encodeValue(original, LIMIT));
      assertThat(restored).isEqualTo(original);
      assertThat(restored.getClass()).isSameInstanceAs(original.getClass());
      assertThat(restored.getValueFingerprint()).isEqualTo(original.getValueFingerprint());
      assertThat(restored.getModifiedTime()).isEqualTo(original.getModifiedTime());
      // Native timestamp-only directories conservatively report a possible modification.
      assertThat(restored.couldBeModifiedSince(original))
          .isEqualTo(original.couldBeModifiedSince(original));
      assertThat(restored.wasModifiedSinceDigest(fs.getPath("/does-not-exist"))).isFalse();
    }
    assertThrows(
        IOException.class,
        () -> codec.encodeValue(FileArtifactValue.createForDirectoryWithHash(null), LIMIT));
  }

  @Test
  public void unsupportedMetadataOwnersForeignFilesystemsAndMalformedRecordsFailClosed()
      throws Exception {
    for (FileArtifactValue value :
        List.of(
            FileArtifactValue.createForRemoteFile(new byte[] {1}, 1, 1),
            FileArtifactValue.createForRemoteFileWithMaterializationData(
                new byte[] {1}, 1, 1, null, false),
            FileArtifactValue.MISSING_FILE_MARKER,
            FileArtifactValue.createForNormalFile(null, null, 1),
            FileArtifactValue.createForNormalFile(new byte[] {1}, null, -1))) {
      assertThat(assertThrows(IOException.class, () -> codec.encodeValue(value, LIMIT)))
          .hasMessageThat()
          .contains("Unsupported source artifact metadata");
    }
    SourceArtifact unsupported =
        source("p/input", () -> Label.parseCanonicalUnchecked("//p:input"));
    assertThrows(IOException.class, () -> codec.encodeKey(unsupported, LIMIT));
    assertThrows(IOException.class, () -> codec.encodeKeyIdentity(unsupported, LIMIT));
    var foreign = new InMemoryFileSystem(DigestHashFunction.SHA256);
    assertThrows(
        IOException.class,
        () ->
            codec.encodeKey(
                new SourceArtifact(
                    ArtifactRoot.asSourceRoot(Root.fromPath(foreign.getPath("/workspace"))),
                    PathFragment.create("p/input"),
                    ArtifactOwner.NULL_OWNER),
                LIMIT));
    byte[] key = codec.encodeKey(source("p/input", ArtifactOwner.NULL_OWNER), LIMIT);
    assertThrows(IOException.class, () -> codec.decodeKey(Arrays.copyOf(key, key.length + 1)));
    assertThrows(IOException.class, () -> codec.decodeKey(Arrays.copyOf(key, key.length - 1)));
    key[6] = 2; // Canonical external-root flag only admits zero or one.
    assertThrows(IOException.class, () -> codec.decodeKey(key));
    assertThrows(
        IOException.class, () -> codec.encodeKey(source("p/input", ArtifactOwner.NULL_OWNER), 12));
    byte[] value =
        codec.encodeValue(FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1), LIMIT);
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(value, value.length + 1)));
    assertThrows(
        IOException.class,
        () -> codec.encodeValue(FileArtifactValue.createForNormalFile(new byte[64], null, 1), 16));
  }

  @Test(timeout = 60000)
  public void oneCanonicalGraphRowPreservesNodeAndDependencyOwnersAfterCollectionAndReopen()
      throws Exception {
    var path = temporary.getRoot().toPath().resolve("owners.sqlite");
    try (var disk = open(path)) {
      for (WeakReference<?> original : publishOwners(disk)) {
        GcFinalization.awaitClear(original);
      }
      // Clearing an external weak reference can precede enqueueing the graph's weak reference.
      GcFinalization.awaitDone(() -> disk.snapshot().liveWrappers() == 0);
      assertThat(disk.snapshot().liveWrappers()).isEqualTo(0);
      assertOwnerRecords(disk);
    }
    try (var reopened = open(path)) {
      assertOwnerRecords(reopened);
    }
  }

  private List<WeakReference<?>> publishOwners(DiskBackedProcessableGraph disk) throws Exception {
    SourceArtifact first = source("p/input", owner("//p:input", "first"));
    SourceArtifact alias = source("p/input", owner("//p:input", "edge"));
    SourceArtifact parent = source("p/parent", ArtifactOwner.NULL_OWNER);
    NodeEntry child = start(disk, first);
    var value = FileArtifactValue.createForNormalFile(new byte[] {1}, null, 1);
    child.setValue(value, IntVersion.of(1), null);
    assertThat(disk.createIfAbsentBatch(null, Reason.OTHER, List.of(alias)).get(alias))
        .isSameInstanceAs(child);
    NodeEntry entry = start(disk, parent);
    entry.addSingletonTemporaryDirectDep(alias);
    assertThat(child.addReverseDepAndCheckIfDone(parent)).isEqualTo(NodeEntry.DependencyState.DONE);
    entry.signalDep(IntVersion.of(1), alias);
    entry.setValue(value, IntVersion.of(1), null);
    return List.of(
        new WeakReference<>(first),
        new WeakReference<>(alias),
        new WeakReference<>(parent),
        new WeakReference<>(child),
        new WeakReference<>(entry),
        new WeakReference<>(value));
  }

  private void assertOwnerRecords(DiskBackedProcessableGraph disk) throws Exception {
    var alias = source("p/input", ArtifactOwner.NULL_OWNER);
    var node = disk.getIfPresent(alias);
    assertThat(((SourceArtifact) node.getKey()).getArtifactOwner())
        .isEqualTo(owner("//p:input", "first"));
    var parent = disk.get(null, Reason.OTHER, source("p/parent", ArtifactOwner.NULL_OWNER));
    assertThat(parent.getDirectDeps()).hasSize(1);
    SourceArtifact dependency = (SourceArtifact) parent.getDirectDeps().iterator().next();
    assertThat(dependency.getArtifactOwner()).isEqualTo(owner("//p:input", "edge"));
    assertThat(disk.getAllNodeEntries()).hasSize(2);
  }

  @Test
  public void nativeArtifactDiagnosticsRetainMissingValuesWhileThrownErrorsRemainUnsupported()
      throws Exception {
    ArtifactFunction function = artifactFunction();
    for (SourceArtifact source :
        List.of(
            source("p/input", owner("//p:input", "diagnostic")),
            source("p/input", ArtifactOwner.NULL_OWNER))) {
      SourceArtifact restored = (SourceArtifact) codec.decodeKey(codec.encodeKey(source, LIMIT));
      assertThat(function.extractTag(restored)).isEqualTo(function.extractTag(source));
      var env = mock(SkyFunction.Environment.class);
      when(env.getValueOrThrow(FileValue.key(source.getRootedPath()), IOException.class))
          .thenReturn(FileStateValue.NONEXISTENT_FILE_STATE_NODE);
      SkyValue missing = function.compute(restored, env);
      assertThat(missing.toString()).isEqualTo(function.compute(source, env).toString());
      // DetailedExitCode renders its protobuf in text format, which escapes apostrophes.
      assertThat(missing.toString())
          .contains(source.getOwnerLabel() == null ? "\\'p/input\\'" : "\\'//p:input\\'");
      assertThat(missing.toString()).contains("SOURCE_INPUT_MISSING");
      var cold = (MissingArtifactValue) codec.decodeValue(codec.encodeValue(missing, LIMIT));
      assertThat(cold.getDetailedExitCode())
          .isEqualTo(((MissingArtifactValue) missing).getDetailedExitCode());
      assertThat(cold.toString()).isEqualTo(missing.toString());
      assertThrows(IOException.class, () -> codec.encodeValue(missing, 16));
      when(env.getValueOrThrow(FileValue.key(source.getRootedPath()), IOException.class))
          .thenThrow(new IOException("denied"));
      SkyFunctionException originalFailure =
          assertThrows(SkyFunctionException.class, () -> function.compute(source, env));
      SkyFunctionException restoredFailure =
          assertThrows(SkyFunctionException.class, () -> function.compute(restored, env));
      assertThat(restoredFailure.getCause().getMessage())
          .isEqualTo(originalFailure.getCause().getMessage());
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> MissingArtifactValue.fromFailureDetail(FailureDetail.getDefaultInstance()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MissingArtifactValue.fromFailureDetail(
                FailureDetail.newBuilder()
                    .setMessage("incorrect category")
                    .setExecution(
                        Execution.newBuilder().setCode(Execution.Code.FILE_WRITE_IO_EXCEPTION))
                    .build()));
  }

  @Test(timeout = 60000)
  public void nativeArtifactFunctionRestoresColdMetadataAndRecomputesAfterFileInvalidation()
      throws Exception {
    exerciseNativeArtifactFunction(false);
  }

  @Test
  public void malformedMissingDiagnosticRecordsFailWithCheckedStorageErrors() throws Exception {
    FailureDetail detail =
        FailureDetail.newBuilder()
            .setMessage("missing input file '//p:input'")
            .setExecution(Execution.newBuilder().setCode(Execution.Code.SOURCE_INPUT_MISSING))
            .build();
    byte[] encoded = codec.encodeValue(MissingArtifactValue.fromFailureDetail(detail), LIMIT);
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(encoded, encoded.length - 1)));
    assertThrows(
        IOException.class, () -> codec.decodeValue(Arrays.copyOf(encoded, encoded.length + 1)));
    for (FailureDetail invalid :
        List.of(
            detail.toBuilder().clearExecution().build(),
            detail.toBuilder()
                .setExecution(
                    Execution.newBuilder().setCode(Execution.Code.FILE_WRITE_IO_EXCEPTION))
                .build())) {
      byte[] wrongDiagnostic = invalid.toByteArray();
      byte[] frame =
          ByteBuffer.allocate(10 + wrongDiagnostic.length)
              .put(encoded, 0, 6)
              .putInt(wrongDiagnostic.length)
              .put(wrongDiagnostic)
              .array();
      assertThat(assertThrows(IOException.class, () -> codec.decodeValue(frame)))
          .hasMessageThat()
          .contains("Invalid missing source artifact diagnostic");
    }
    encoded[3] = 0x31;
    assertThrows(IOException.class, () -> codec.decodeValue(encoded));
  }

  @Test(timeout = 60000)
  public void nativeMissingSourceRestoresColdDiagnosticAndRecomputesWhenFileAppears()
      throws Exception {
    exerciseNativeArtifactFunction(true);
  }

  private void exerciseNativeArtifactFunction(boolean initiallyMissing) throws Exception {
    root.asPath().getRelative("p").createDirectoryAndParents();
    SourceArtifact input = source("p/input", owner("//p:input", "native"));
    if (!initiallyMissing) {
      FileSystemUtils.writeContentAsLatin1(input.getPath(), "old");
    }
    var output = fs.getPath("/output");
    var locator =
        new AtomicReference<>(
            new PathPackageLocator(
                output,
                ImmutableList.of(root),
                ImmutableList.of(BuildFileName.BUILD_DOT_BAZEL, BuildFileName.BUILD)));
    var directories =
        new BlazeDirectories(
            new ServerDirectories(fs.getPath("/install"), output, output), root.asPath(), "bazel");
    var external =
        ExternalFilesHelper.createForTesting(
            locator,
            ExternalFilesHelper.ExternalFileAction.DEPEND_ON_EXTERNAL_PKG_FOR_EXTERNAL_REPO_PATHS,
            directories);
    var calls = new AtomicInteger();
    var observed = new AtomicReference<WeakReference<SkyValue>>();
    ArtifactFunction artifact = artifactFunction();
    var functions =
        ImmutableMap.<com.google.devtools.build.skyframe.SkyFunctionName, SkyFunction>builder()
            .put(
                input.getRootedPath().functionName(),
                new FileStateFunction(() -> null, SyscallCache.NO_CACHE, external))
            .put(SkyFunctions.FILE, new FileFunction(locator, directories))
            .put(
                Artifact.ARTIFACT,
                (key, env) -> {
                  calls.incrementAndGet();
                  SkyValue value = artifact.compute(key, env);
                  if (value != null && observed.get() == null) {
                    observed.set(new WeakReference<>(value));
                  }
                  return value;
                })
            .buildOrThrow();
    var changes = new SequencedRecordingDifferencer();
    var evaluator =
        new InMemoryMemoizingEvaluator(
            functions,
            changes,
            EvaluationProgressReceiver.NULL,
            GraphInconsistencyReceiver.THROWING,
            EventFilter.FULL_STORAGE,
            new EmittedEventState(),
            true,
            false);
    try (var disk = open(temporary.getRoot().toPath().resolve("artifact.sqlite"))) {
      evaluator.injectGraphTransformerForTesting(
          new MemoizingEvaluator.GraphTransformerForTesting() {
            @Override
            public InMemoryGraph transform(InMemoryGraph unused) {
              return disk;
            }

            @Override
            public ProcessableGraph transform(ProcessableGraph unused) {
              return disk;
            }
          });
      var context =
          EvaluationContext.newBuilder()
              .setParallelism(2)
              .setEventHandler(new StoredEventHandler())
              .build();
      assertArtifact(evaluator, context, input, initiallyMissing ? -1 : 3);
      GcFinalization.awaitClear(observed.get());
      int firstCalls = calls.get();
      assertArtifact(evaluator, context, input, initiallyMissing ? -1 : 3);
      assertThat(calls.get()).isEqualTo(firstCalls);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
      FileSystemUtils.writeContentAsLatin1(input.getPath(), "replacement");
      changes.invalidate(List.of(input.getRootedPath()));
      assertArtifact(evaluator, context, input, 11);
      assertThat(calls.get()).isGreaterThan(firstCalls);
      assertThat(disk.snapshot().activeDelegates()).isEqualTo(0);
    }
  }

  private static void assertArtifact(
      InMemoryMemoizingEvaluator evaluator,
      EvaluationContext context,
      SourceArtifact key,
      long size)
      throws Exception {
    var result = evaluator.<SkyValue>evaluate(List.of(key), context);
    assertThat(result.hasError()).isFalse();
    if (size < 0) {
      var missing = (MissingArtifactValue) result.get(key);
      assertThat(missing.getDetailedExitCode().getFailureDetail().getExecution().getCode())
          .isEqualTo(Execution.Code.SOURCE_INPUT_MISSING);
      assertThat(missing.getDetailedExitCode().getFailureDetail().getMessage())
          .contains(key.getOwnerLabel().getCanonicalForm());
    } else {
      var file = (FileArtifactValue) result.get(key);
      assertThat(file.getSize()).isEqualTo(size);
      assertThat(file.getDigest()).isEqualTo(key.getPath().getDigest());
    }
  }

  private static ArtifactFunction artifactFunction() {
    return new ArtifactFunction(
        () -> true,
        MetadataConsumerForMetrics.NO_OP,
        SyscallCache.NO_CACHE,
        null,
        () -> {
          throw new AssertionError("Source artifacts must not use remote analysis caching");
        });
  }

  private DiskBackedProcessableGraph open(java.nio.file.Path path) throws IOException {
    return new DiskBackedProcessableGraph(
        path, codec, new DiskBackedProcessableGraph.Limits(8L << 20, LIMIT, LIMIT));
  }

  private static NodeEntry start(DiskBackedProcessableGraph disk, SkyKey key) throws Exception {
    NodeEntry entry = disk.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    assertThat(entry.addReverseDepAndCheckIfDone(null))
        .isEqualTo(NodeEntry.DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    return entry;
  }

  private SourceArtifact source(String path, ArtifactOwner owner) {
    return new SourceArtifact(ArtifactRoot.asSourceRoot(root), PathFragment.create(path), owner);
  }

  private static ConfiguredTargetKey owner(String label, String option) {
    return ConfiguredTargetKey.builder()
        .setLabel(Label.parseCanonicalUnchecked(label))
        .setConfigurationKey(
            BuildConfigurationKey.create(
                BuildOptions.builder()
                    .addStarlarkOption(Label.parseCanonicalUnchecked("//flags:mode"), option)
                    .build()))
        .build();
  }
}
