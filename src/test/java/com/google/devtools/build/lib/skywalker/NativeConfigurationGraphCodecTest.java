// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.FileStateValue;
import com.google.devtools.build.lib.analysis.BlazeDirectories;
import com.google.devtools.build.lib.analysis.config.BuildConfigurationValue;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.skywalker.NativeConfigurationGraphCodec.RuntimeBinding;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.Limits;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.NodeEntry;
import com.google.devtools.build.skyframe.QueryableGraph.Reason;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native configuration closure through authenticated graph records, without analysis on read. */
@RunWith(JUnit4.class)
public final class NativeConfigurationGraphCodecTest extends BuildViewTestCase {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private static final int PAGE_BYTES = 1 << 20;
  private static final SerializationLimits CODEC_LIMITS =
      new SerializationLimits(500000, 100000, 128, 65536, 1000000, 64L << 20);
  private static final Limits GRAPH_LIMITS = new Limits(32L << 20, PAGE_BYTES, PAGE_BYTES);
  private static final String IMPLEMENTATION = "ef".repeat(32);
  private final UUID epoch = UUID.randomUUID();

  private RuntimeBinding runtime() throws Exception {
    return new RuntimeBinding(fileSystem, getTargetConfiguration().getDirectories());
  }

  private NativeConfigurationGraphCodec codec(RuntimeBinding runtime) {
    return codec(runtime, CODEC_LIMITS, IMPLEMENTATION);
  }

  private NativeConfigurationGraphCodec codec(
      RuntimeBinding runtime, SerializationLimits limits, String implementation) {
    var classes = ruleClassProvider.getFragmentRegistry().getOptionsClasses();
    var keys =
        new NativeActionGraphCodec(
            new NativeGraphMetadataCodec(fileSystem, epoch, PAGE_BYTES),
            fileSystem,
            classes,
            IMPLEMENTATION,
            CODEC_LIMITS,
            PAGE_BYTES);
    return new NativeConfigurationGraphCodec(
        keys, runtime, classes, implementation, limits, PAGE_BYTES);
  }

  @Test
  public void nativeTargetExecutionAndTrimmedConfigurationsKeepRecordedState() throws Exception {
    useConfiguration("--compilation_mode=opt", "--define=graph=value", "--action_env=SET=value");
    scratch.file("graph/BUILD", "filegroup(name='files', srcs=['source.txt'])");
    scratch.file("graph/source.txt", "source");
    var target = getConfiguredTarget("//graph:files");
    RuntimeBinding runtime = runtime();
    for (BuildConfigurationValue source :
        ImmutableList.of(
            getTargetConfiguration(), getExecConfiguration(), getConfiguration(target))) {
      source.toBuildEvent();
      byte[] record = codec(runtime).encodeValue(source, PAGE_BYTES);
      var restored = (BuildConfigurationValue) codec(runtime).decodeValue(record);
      assertThat(restored).isEqualTo(source);
      assertThat(restored).isNotSameInstanceAs(source);
      assertThat(restored.getDirectories()).isSameInstanceAs(source.getDirectories());
      assertThat(restored.getFragments().keySet())
          .containsExactlyElementsIn(source.getFragments().keySet());
      assertThat(restored.getOptions()).isNotSameInstanceAs(source.getOptions());
      assertThat(restored.serializationData().options())
          .isSameInstanceAs(restored.getOptions().get(CoreOptions.class));
      assertThat(restored.serializationData().buildEvent()).isNotNull();
      assertThat(restored.toBuildEvent())
          .isSameInstanceAs(restored.serializationData().buildEvent());
      assertThat(restored.getEventId())
          .isSameInstanceAs(restored.serializationData().buildEvent().getEventId());
      assertThat(restored.toBuildEvent().asStreamProto(null))
          .isEqualTo(source.toBuildEvent().asStreamProto(null));
    }
  }

  private record Published(
      byte[] key, ImmutableList<WeakReference<?>> originals, String checksum) {}

  private Published publishAndForget(
      DiskBackedProcessableGraph graph, NativeConfigurationGraphCodec codec) throws Exception {
    // Decode a private native snapshot so the test harness's own cached configuration is not an
    // accidental owner of this generation. No live baseline is used by either graph reader.
    var value =
        (BuildConfigurationValue)
            codec.decodeValue(codec.encodeValue(getTargetConfiguration(), PAGE_BYTES));
    value.toBuildEvent();
    BuildConfigurationKey key = value.getKey();
    var entry = graph.createIfAbsentBatch(null, Reason.OTHER, List.of(key)).get(key);
    var dependency =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:dependency"))
            .build();
    var parent =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonicalUnchecked("//graph:parent"))
            .build();
    assertThat(entry.addReverseDepAndCheckIfDone(parent))
        .isEqualTo(NodeEntry.DependencyState.NEEDS_SCHEDULING);
    entry.markRebuilding();
    entry.addSingletonTemporaryDirectDep(dependency);
    entry.signalDep(IntVersion.of(1), dependency);
    entry.setValue(value, IntVersion.of(7), null);
    var originals =
        ImmutableList.<WeakReference<?>>builder()
            .add(
                new WeakReference<>(value),
                new WeakReference<>(value.getOptions()),
                new WeakReference<>(value.getFragments()));
    value.getFragments().values().forEach(fragment -> originals.add(new WeakReference<>(fragment)));
    return new Published(codec.encodeKey(key, PAGE_BYTES), originals.build(), value.checksum());
  }

  @Test(timeout = 60000)
  public void sqliteGraphReopensColdConfigurationWithVersionsAndEdgesWithoutReanalysis()
      throws Exception {
    RuntimeBinding runtime = runtime();
    Path database = temporary.newFolder().toPath().resolve("configuration.sqlite");
    Published published;
    try (var graph = new DiskBackedProcessableGraph(database, codec(runtime), GRAPH_LIMITS)) {
      published = publishAndForget(graph, codec(runtime));
      assertThat(graph.snapshot().doneNodes()).isEqualTo(1);
    }
    for (var original : published.originals()) {
      GcFinalization.awaitClear(original);
    }
    // The test creates no evaluator and supplies no SkyFunctions to this reopened backend.
    try (var graph = new DiskBackedProcessableGraph(database, codec(runtime), GRAPH_LIMITS)) {
      var key = codec(runtime).decodeKey(published.key());
      var entry = graph.get(null, Reason.OTHER, key);
      assertThat(entry.isDone()).isTrue();
      assertThat(entry.getVersion()).isEqualTo(IntVersion.of(7));
      assertThat(entry.getDirectDeps())
          .containsExactly(
              ConfiguredTargetKey.builder()
                  .setLabel(Label.parseCanonicalUnchecked("//graph:dependency"))
                  .build());
      assertThat(entry.getReverseDepsForDoneEntry())
          .containsExactly(
              ConfiguredTargetKey.builder()
                  .setLabel(Label.parseCanonicalUnchecked("//graph:parent"))
                  .build());
      var restored = (BuildConfigurationValue) entry.getValue();
      assertThat(restored.checksum()).isEqualTo(published.checksum());
      assertThat(restored.getDirectories())
          .isSameInstanceAs(getTargetConfiguration().getDirectories());
      assertThat(restored.serializationData().buildEvent()).isNotNull();
      assertThat(restored.toBuildEvent())
          .isSameInstanceAs(restored.serializationData().buildEvent());
      assertThat(graph.snapshot().payloadBytesRead()).isGreaterThan(0);
    }
    assertThrows(
        IOException.class,
        () -> new DiskBackedProcessableGraph(database, codec(runtime()), GRAPH_LIMITS));
    try (var graph = new DiskBackedProcessableGraph(database, codec(runtime), GRAPH_LIMITS)) {
      assertThat(graph.snapshot().doneNodes()).isEqualTo(1);
    }
  }

  @Test
  public void exactRuntimeAndImplementationBindingsRejectBeforeBodyDecode() throws Exception {
    RuntimeBinding runtime = runtime();
    byte[] record = codec(runtime).encodeValue(getTargetConfiguration(), PAGE_BYTES);
    assertThat(codec(runtime()).formatId()).isNotEqualTo(codec(runtime).formatId());
    assertThrows(IOException.class, () -> codec(runtime()).decodeValue(record));
    assertThrows(
        IOException.class, () -> codec(runtime, CODEC_LIMITS, "ab".repeat(32)).decodeValue(record));
    var original = getTargetConfiguration().getDirectories();
    var equalPaths =
        new BlazeDirectories(
            original.getServerDirectories(), original.getWorkingDirectory(), "bazel");
    var other = codec(new RuntimeBinding(fileSystem, equalPaths));
    assertThrows(IOException.class, () -> other.encodeValue(getTargetConfiguration(), PAGE_BYTES));
    assertThrows(IOException.class, () -> other.decodeValue(record));
    assertThat(codec(runtime).formatId().length()).isAtMost(256);
  }

  @Test
  public void malformedAndOversizeRecordsNeverProduceConfigurations() throws Exception {
    var codec = codec(runtime());
    byte[] record = codec.encodeValue(getTargetConfiguration(), PAGE_BYTES);
    for (int length :
        new int[] {0, 4, 37, record.length / 2, record.length - 1, record.length + 1}) {
      assertThrows(IOException.class, () -> codec.decodeValue(Arrays.copyOf(record, length)));
    }
    byte[] magic = record.clone();
    magic[0] ^= 1;
    assertThrows(IOException.class, () -> codec.decodeValue(magic));
    byte[] tag = record.clone();
    tag[37] = 2;
    assertThrows(IOException.class, () -> codec.decodeValue(tag));
    assertThrows(IOException.class, () -> codec.decodeValue(new byte[PAGE_BYTES + 1]));
    assertThrows(
        IOException.class, () -> codec.encodeValue(getTargetConfiguration(), record.length - 1));
    assertThrows(IOException.class, () -> codec.encodeValue(getTargetConfiguration(), 37));
    assertThat(codec.decodeValue(record)).isInstanceOf(BuildConfigurationValue.class);
  }

  @Test
  public void finiteConfigurationReadAndWriteHonorAdmissionAndRecoverOnFreshOperations()
      throws Exception {
    RuntimeBinding runtime = runtime();
    byte[] record = codec(runtime).encodeValue(getTargetConfiguration(), PAGE_BYTES);
    var limited = codec(runtime, new SerializationLimits(8, 4, 2, 1, 1, 128), IMPLEMENTATION);
    assertThat(limited.formatId()).isEqualTo(codec(runtime).formatId());
    assertThrows(
        IOException.class, () -> limited.encodeValue(getTargetConfiguration(), PAGE_BYTES));
    assertThrows(IOException.class, () -> limited.decodeValue(record));
    assertThat(codec(runtime).decodeValue(record)).isEqualTo(getTargetConfiguration());
  }

  @Test
  public void ordinaryValuesAndNativeIdentitiesKeepExplicitDelegation() throws Exception {
    var codec = codec(runtime());
    assertThat(
            codec.decodeValue(
                codec.encodeValue(FileStateValue.NONEXISTENT_FILE_STATE_NODE, PAGE_BYTES)))
        .isSameInstanceAs(FileStateValue.NONEXISTENT_FILE_STATE_NODE);
    var key = getTargetConfiguration().getKey();
    assertThat(codec.decodeKey(codec.encodeKey(key, PAGE_BYTES))).isEqualTo(key);
    assertThat(codec.encodeKeyIdentity(key, PAGE_BYTES)).isNotEmpty();
    assertThat(codec.decodeVersion(codec.encodeVersion(IntVersion.of(17), PAGE_BYTES)))
        .isEqualTo(IntVersion.of(17));
  }
}
