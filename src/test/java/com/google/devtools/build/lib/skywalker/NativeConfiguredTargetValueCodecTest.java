// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.FileProvider;
import com.google.devtools.build.lib.analysis.FilesToRunProvider;
import com.google.devtools.build.lib.analysis.OutputGroupInfo;
import com.google.devtools.build.lib.analysis.Runfiles;
import com.google.devtools.build.lib.analysis.RunfilesProvider;
import com.google.devtools.build.lib.analysis.TransitiveInfoProvider;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMap;
import com.google.devtools.build.lib.analysis.TransitiveInfoProviderMapBuilder;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.configuredtargets.RuleConfiguredTarget;
import com.google.devtools.build.lib.analysis.constraints.EnvironmentCollection;
import com.google.devtools.build.lib.analysis.constraints.SupportedEnvironments;
import com.google.devtools.build.lib.analysis.constraints.SupportedEnvironmentsProvider;
import com.google.devtools.build.lib.analysis.test.InstrumentedFilesInfo;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.packages.Info;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.RuleConfiguredTargetValue;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.util.Fingerprint;
import com.google.devtools.build.lib.vfs.PathFragment;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Complete local native filegroup values, with one identity context across all providers. */
@RunWith(JUnit4.class)
public final class NativeConfiguredTargetValueCodecTest extends BuildViewTestCase {
  private static final String IMPLEMENTATION = "ab".repeat(32);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20);

  @Override
  protected boolean allowExternalRepositories() {
    return true;
  }

  private NativeConfiguredTargetValueCodec codec() {
    return new NativeConfiguredTargetValueCodec(
        fileSystem,
        ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
        IMPLEMENTATION,
        LIMITS,
        4 << 20);
  }

  private void fixture() throws Exception {
    scratch.file("leaf/BUILD", "exports_files(['source.txt', 'data.txt'])");
    scratch.file("leaf/source.txt", "source");
    scratch.file("leaf/data.txt", "data");
    scratch.file(
        "probe/BUILD",
        """
        genrule(name='producer', srcs=['//leaf:source.txt'], outs=['generated.txt'], cmd='cat $< > $@')
        filegroup(name='empty')
        filegroup(name='single', srcs=['//leaf:source.txt'])
        filegroup(name='left', srcs=[':producer', '//leaf:source.txt'])
        filegroup(name='right', srcs=[':producer', '//leaf:source.txt'])
        filegroup(name='files', srcs=[':left', ':right'], data=['//leaf:data.txt'])
        """);
  }

  private RuleConfiguredTargetValue nativeValue(String label) throws Exception {
    var target = (RuleConfiguredTarget) getConfiguredTarget(label);
    assertThat(target).isNotNull();
    return (RuleConfiguredTargetValue)
        skyframeExecutor
            .getEvaluator()
            .getExistingValue(ConfiguredTargetKey.fromConfiguredTarget(target));
  }

  private byte[] encode(RuleConfiguredTargetValue value) throws Exception {
    var out = new ByteArrayOutputStream();
    codec().write(value, out);
    return out.toByteArray();
  }

  private RuleConfiguredTargetValue withOptionLists(List<String> list) throws Exception {
    var original = nativeValue("//probe:empty");
    var target = original.getConfiguredTarget();
    var options =
        BuildOptions.of(
            ImmutableList.of(CoreOptions.class), "--cpu=ct-snapshot-" + UUID.randomUUID());
    var core = options.get(CoreOptions.class);
    // Set the quiescent option snapshot before any key/checksum observes it.
    core.setDefaultFeatures(list);
    core.setHostFeatures(list);
    var key =
        ConfiguredTargetKey.builder()
            .setLabel(target.getLabel())
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .build();
    return new RuleConfiguredTargetValue(
        RuleConfiguredTarget.fromSerialization(
            key,
            target.getVisibility(),
            target.getProvidersForSerialization(),
            target.getConfigConditions(),
            target.getImplicitDeps(),
            target.getRuleClassId(),
            target.getActions()),
        original.getTransitivePackages());
  }

  private record OptionSnapshot(
      byte[] bytes,
      WeakReference<BuildOptions> options,
      WeakReference<ConfiguredTargetKey> key,
      WeakReference<List<String>> list) {}

  private OptionSnapshot forgetOptionSnapshot(boolean immutable) throws Exception {
    List<String> list = immutable ? ImmutableList.of("shared") : new ArrayList<>(List.of("shared"));
    var value = withOptionLists(list);
    var key = (ConfiguredTargetKey) value.getConfiguredTarget().getLookupKey();
    return new OptionSnapshot(
        encode(value),
        new WeakReference<>(key.getConfigurationKey().getOptions()),
        new WeakReference<>(key),
        new WeakReference<>(list));
  }

  @Test
  public void coldConfigurationSnapshotsPreserveSharedMutableAndImmutableListOccurrences()
      throws Exception {
    fixture();
    for (boolean immutable : new boolean[] {false, true}) {
      var record = forgetOptionSnapshot(immutable);
      GcFinalization.awaitClear(record.key());
      GcFinalization.awaitClear(record.options());
      GcFinalization.awaitClear(record.list());
      var restored = codec().read(record.bytes());
      var options =
          restored
              .getConfiguredTarget()
              .getLookupKey()
              .getConfigurationKey()
              .getOptions()
              .get(CoreOptions.class);
      assertThat(options.getDefaultFeatures()).containsExactly("shared");
      assertThat(options.getDefaultFeatures()).isSameInstanceAs(options.getHostFeatures());
      assertThat(options.getDefaultFeatures())
          .isInstanceOf(immutable ? ImmutableList.class : ArrayList.class);
    }
  }

  @Test
  public void unsupportedOptionContainersRejectWithoutPoisoningTheNextOperation() throws Exception {
    fixture();
    var value = withOptionLists(new LinkedList<>(List.of("shared")));
    assertThrows(SerializationException.class, () -> encode(value));
    var supported = withOptionLists(new ArrayList<>(List.of("shared")));
    assertThat(codec().read(encode(supported)).getConfiguredTarget().getLabel())
        .isEqualTo(supported.getConfiguredTarget().getLabel());
  }

  @Test
  public void nativeFilegroupsRestoreCompleteProvidersPackagesAndCrossFieldAliases()
      throws Exception {
    fixture();
    useConfiguration("--compilation_mode=opt", "--define=local=envelope", "--test_arg=trimmed");
    for (String label : ImmutableList.of("//probe:empty", "//probe:single", "//probe:files")) {
      var original = nativeValue(label);
      assertThat(original.getTransitivePackages()).isNotNull();
      var emptyEnvironments = new EnvironmentCollection.Builder().build();
      assertThat(original.getConfiguredTarget().getProvider(SupportedEnvironmentsProvider.class))
          .isSameInstanceAs(
              SupportedEnvironments.create(
                  emptyEnvironments, emptyEnvironments, ImmutableMap.of()));
      var restored = codec().read(encode(original));
      assertComplete(original, restored);
      assertThat(restored.getConfiguredTarget().getLookupKey())
          .isEqualTo(original.getConfiguredTarget().getLookupKey());
      assertThat(restored.getActions())
          .isSameInstanceAs(restored.getConfiguredTarget().getActions());
      assertThat(restored.getTransitivePackages().toList())
          .containsExactlyElementsIn(original.getTransitivePackages().toList())
          .inOrder();
    }
  }

  @Test
  public void cachedRunfilesDagAndOutputGroupShareTheSameEnvelopeMemo() throws Exception {
    fixture();
    var original = nativeValue("//probe:files");
    RuleConfiguredTarget target = original.getConfiguredTarget();
    Runfiles runfiles = target.getProvider(RunfilesProvider.class).getDataRunfiles();
    NestedSet<Artifact> cached = runfiles.getAllArtifacts();
    var providers =
        new TransitiveInfoProviderMapBuilder()
            .addAll(target.getProvidersForSerialization())
            .put(RunfilesProvider.class, RunfilesProvider.simple(runfiles))
            .put(OutputGroupInfo.fromSerialization(ImmutableMap.of("shared_cache", cached)))
            .build();
    var withCache = withProviders(original, providers);
    var restored = codec().read(encode(withCache));
    assertComplete(withCache, restored);
    var restoredTarget = restored.getConfiguredTarget();
    var restoredRunfiles = restoredTarget.getProvider(RunfilesProvider.class).getDataRunfiles();
    assertThat(restoredTarget.getProvider(RunfilesProvider.class).getDefaultRunfiles())
        .isSameInstanceAs(restoredRunfiles);
    assertThat(restoredRunfiles.serializationData().cachedAllArtifacts())
        .isSameInstanceAs(OutputGroupInfo.get(restoredTarget).getOutputGroup("shared_cache"));
    assertThat(restoredRunfiles.getAllArtifacts())
        .isSameInstanceAs(restoredRunfiles.serializationData().cachedAllArtifacts());
  }

  @Test
  public void emptyNativeConstantsAndNullPackageStateArePreserved() throws Exception {
    fixture();
    var original = nativeValue("//probe:empty");
    var clearedPackages = new RuleConfiguredTargetValue(original.getConfiguredTarget(), null);
    var restored = codec().read(encode(clearedPackages));
    assertComplete(clearedPackages, restored);
    assertThat(restored.getTransitivePackages()).isNull();
    assertThat(restored.getConfiguredTarget().getProvider(FileProvider.class))
        .isSameInstanceAs(FileProvider.EMPTY);
    assertThat(restored.getConfiguredTarget().getProvider(FilesToRunProvider.class))
        .isSameInstanceAs(FilesToRunProvider.EMPTY);
  }

  private record Forgotten(
      byte[] bytes,
      WeakReference<RuleConfiguredTargetValue> value,
      WeakReference<RuleConfiguredTarget> target,
      WeakReference<TransitiveInfoProviderMap> providers) {}

  private Forgotten forgetNativeValue() throws Exception {
    var value = nativeValue("//probe:files");
    var record =
        new Forgotten(
            encode(value),
            new WeakReference<>(value),
            new WeakReference<>(value.getConfiguredTarget()),
            new WeakReference<>(value.getConfiguredTarget().getProvidersForSerialization()));
    skyframeExecutor.resetEvaluator();
    return record;
  }

  @Test
  public void nativeOuterValueAndProvidersCollectBeforeFreshCodecHydration() throws Exception {
    fixture();
    Forgotten record = forgetNativeValue();
    GcFinalization.awaitClear(record.value());
    GcFinalization.awaitClear(record.target());
    GcFinalization.awaitClear(record.providers());
    for (int i = 0; i < 3; i++) {
      var restored = codec().read(record.bytes());
      assertThat(restored.getConfiguredTarget().getLabel().toString()).isEqualTo("//probe:files");
      assertThat(
              restored
                  .getConfiguredTarget()
                  .getProvider(FileProvider.class)
                  .getFilesToBuild()
                  .toList())
          .hasSize(2);
      assertThat(restored.getTransitivePackages()).isNotNull();
    }
  }

  private static final class UnknownProvider implements TransitiveInfoProvider {}

  @Test
  public void environmentProviderAbsenceIsPreservedAndNonemptyNativeObservationIsRejected()
      throws Exception {
    fixture();
    var original = nativeValue("//probe:empty");
    var source = original.getConfiguredTarget().getProvidersForSerialization();
    var withoutEnvironments = new TransitiveInfoProviderMapBuilder();
    for (int i = 0; i < source.getProviderCount(); i++) {
      Object value = source.getProviderInstanceAt(i);
      if (source.getProviderKeyAt(i) == SupportedEnvironmentsProvider.class) {
        continue;
      }
      if (value instanceof TransitiveInfoProvider nativeProvider) {
        withoutEnvironments.add(nativeProvider);
      } else {
        withoutEnvironments.put((Info) value);
      }
    }
    var absent = withProviders(original, withoutEnvironments.build());
    var restored = codec().read(encode(absent));
    assertComplete(absent, restored);
    assertThat(restored.getConfiguredTarget().getProvider(SupportedEnvironmentsProvider.class))
        .isNull();
    scratch.file(
        "constraints/BUILD",
        """
        environment(name='env')
        environment_group(name='group', environments=[':env'], defaults=[':env'])
        filegroup(name='restricted', restricted_to=[':env'])
        """);
    var restricted = nativeValue("//constraints:restricted");
    assertThat(
            restricted
                .getConfiguredTarget()
                .getProvider(SupportedEnvironmentsProvider.class)
                .getStaticEnvironments()
                .getEnvironments())
        .isNotEmpty();
    assertThrows(SerializationException.class, () -> encode(restricted));
  }

  @Test
  public void unknownProvidersActionsAndClearedTargetsAreRejected() throws Exception {
    fixture();
    var original = nativeValue("//probe:files");
    var providers =
        new TransitiveInfoProviderMapBuilder()
            .addAll(original.getConfiguredTarget().getProvidersForSerialization())
            .put(UnknownProvider.class, new UnknownProvider())
            .build();
    assertThrows(SerializationException.class, () -> encode(withProviders(original, providers)));
    assertThrows(SerializationException.class, () -> encode(nativeValue("//probe:producer")));
    var cleared = new RuleConfiguredTargetValue(original.getConfiguredTarget(), null);
    cleared.clear(true);
    assertThrows(SerializationException.class, () -> encode(cleared));
  }

  @Test
  public void callbackAndSymlinkRunfilesAreRejectedWithoutInvokingCallbacks() throws Exception {
    fixture();
    var original = nativeValue("//probe:single");
    Artifact file =
        original
            .getConfiguredTarget()
            .getProvider(FileProvider.class)
            .getFilesToBuild()
            .getSingleton();
    var calls = new AtomicInteger();
    var supplier =
        new Runfiles.EmptyFilesSupplier() {
          @Override
          public Iterable<PathFragment> getExtraPaths(Set<PathFragment> paths) {
            calls.incrementAndGet();
            throw new AssertionError("Serialization must not invoke native callbacks");
          }

          @Override
          public void fingerprint(Fingerprint fingerprint) {
            calls.incrementAndGet();
            throw new AssertionError("Serialization must not fingerprint native callbacks");
          }
        };
    for (Runfiles invalid :
        ImmutableList.of(
            new Runfiles.Builder("workspace")
                .addArtifact(file)
                .setEmptyFilesSupplier(supplier)
                .build(),
            new Runfiles.Builder("workspace")
                .addSymlink(PathFragment.create("link"), file)
                .build())) {
      var providers =
          new TransitiveInfoProviderMapBuilder()
              .addAll(original.getConfiguredTarget().getProvidersForSerialization())
              .put(RunfilesProvider.class, RunfilesProvider.simple(invalid))
              .build();
      assertThrows(SerializationException.class, () -> encode(withProviders(original, providers)));
    }
    assertThat(calls.get()).isEqualTo(0);
  }

  @Test
  public void malformedIdentityTruncationTrailingBytesAndAllocationLimitsFailClosed()
      throws Exception {
    fixture();
    var original = nativeValue("//probe:single");
    byte[] bytes = encode(original);
    for (int length : new int[] {0, 36, bytes.length / 2, bytes.length - 1}) {
      byte[] truncated = Arrays.copyOf(bytes, length);
      assertThrows(SerializationException.class, () -> codec().read(truncated));
    }
    byte[] wrongFormat = bytes.clone();
    wrongFormat[4] = 2; // Previous envelope omitted exact raw option snapshot occurrences.
    assertThrows(SerializationException.class, () -> codec().read(wrongFormat));
    var wrongRuntime =
        new NativeConfiguredTargetValueCodec(
            fileSystem,
            ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
            "cd".repeat(32),
            LIMITS,
            4 << 20);
    assertThrows(SerializationException.class, () -> wrongRuntime.read(bytes));
    assertThrows(
        SerializationException.class, () -> codec().read(Arrays.copyOf(bytes, bytes.length + 1)));
    var tiny =
        new NativeConfiguredTargetValueCodec(
            fileSystem,
            ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
            IMPLEMENTATION,
            new SerializationLimits(100000, 10000, 128, 65536, 1000000, 100),
            4 << 20);
    assertThat(assertThrows(SerializationException.class, () -> tiny.read(bytes)))
        .hasMessageThat()
        .contains("allocation bytes");
    var shortRecord =
        new NativeConfiguredTargetValueCodec(
            fileSystem,
            ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
            IMPLEMENTATION,
            LIMITS,
            256);
    assertThrows(SerializationException.class, () -> shortRecord.read(bytes));
    var output = new ByteArrayOutputStream();
    assertThrows(SerializationException.class, () -> shortRecord.write(original, output));
    assertThat(output.size()).isAtMost(256);
  }

  private static RuleConfiguredTargetValue withProviders(
      RuleConfiguredTargetValue value, TransitiveInfoProviderMap providers) {
    RuleConfiguredTarget t = value.getConfiguredTarget();
    return new RuleConfiguredTargetValue(
        RuleConfiguredTarget.fromSerialization(
            t.getLookupKey(),
            t.getVisibility(),
            providers,
            t.getConfigConditions(),
            t.getImplicitDeps(),
            t.getRuleClassId(),
            t.getActions()),
        value.getTransitivePackages());
  }

  private static void assertComplete(
      RuleConfiguredTargetValue expected, RuleConfiguredTargetValue actual) {
    RuleConfiguredTarget a = expected.getConfiguredTarget();
    RuleConfiguredTarget b = actual.getConfiguredTarget();
    var forward = new IdentityHashMap<Object, Object>();
    var reverse = new IdentityHashMap<Object, Object>();
    assertThat(b.getRuleClassId()).isEqualTo(a.getRuleClassId());
    assertThat(b.getImplicitDeps()).isEqualTo(a.getImplicitDeps());
    assertThat(b.getConfigConditions()).isEqualTo(a.getConfigConditions());
    assertThat(b.getActions()).isEqualTo(a.getActions());
    shape(a.getVisibility(), b.getVisibility(), forward, reverse);
    shape(expected.getTransitivePackages(), actual.getTransitivePackages(), forward, reverse);
    var left = a.getProvidersForSerialization();
    var right = b.getProvidersForSerialization();
    assertThat(right.getProviderCount()).isEqualTo(left.getProviderCount());
    for (int i = 0; i < left.getProviderCount(); i++) {
      assertThat(right.getProviderKeyAt(i)).isEqualTo(left.getProviderKeyAt(i));
      Object x = left.getProviderInstanceAt(i);
      Object y = right.getProviderInstanceAt(i);
      assertThat(y.getClass()).isEqualTo(x.getClass());
      if (x instanceof FileProvider p) {
        shape(p.getFilesToBuild(), ((FileProvider) y).getFilesToBuild(), forward, reverse);
      } else if (x instanceof FilesToRunProvider p) {
        var q = (FilesToRunProvider) y;
        shape(p.getFilesToRun(), q.getFilesToRun(), forward, reverse);
        shape(p.getExecutable(), q.getExecutable(), forward, reverse);
        assertThat(q.getRunfilesSupport()).isNull();
      } else if (x instanceof RunfilesProvider p) {
        var q = (RunfilesProvider) y;
        runfiles(p.getDefaultRunfiles(), q.getDefaultRunfiles(), forward, reverse);
        runfiles(p.getDataRunfiles(), q.getDataRunfiles(), forward, reverse);
      } else if (x instanceof InstrumentedFilesInfo p) {
        var q = (InstrumentedFilesInfo) y;
        shape(p.getInstrumentedFiles(), q.getInstrumentedFiles(), forward, reverse);
        shape(
            p.getInstrumentationMetadataFiles(),
            q.getInstrumentationMetadataFiles(),
            forward,
            reverse);
        shape(p.getBaselineCoverageArtifacts(), q.getBaselineCoverageArtifacts(), forward, reverse);
        shape(p.getCoverageSupportFiles(), q.getCoverageSupportFiles(), forward, reverse);
        shape(p.getReportedToActualSources(), q.getReportedToActualSources(), forward, reverse);
        assertThat(q.getCoverageEnvironment()).isEqualTo(p.getCoverageEnvironment());
      } else if (x instanceof OutputGroupInfo p) {
        var q = (OutputGroupInfo) y;
        assertThat(ImmutableList.copyOf(q)).containsExactlyElementsIn(p).inOrder();
        for (String name : p) {
          shape(p.getOutputGroup(name), q.getOutputGroup(name), forward, reverse);
        }
      } else if (x instanceof SupportedEnvironments p) {
        assertThat(y).isSameInstanceAs(p);
        assertThat(p.getStaticEnvironments().getEnvironments()).isEmpty();
        assertThat(p.getRefinedEnvironments().getEnvironments()).isEmpty();
      } else {
        throw new AssertionError(x.getClass());
      }
    }
  }

  private static void runfiles(
      Runfiles a,
      Runfiles b,
      IdentityHashMap<Object, Object> forward,
      IdentityHashMap<Object, Object> reverse) {
    Object previous = forward.putIfAbsent(a, b);
    if (previous != null) {
      assertThat(b).isSameInstanceAs(previous);
    } else {
      assertThat(reverse.put(b, a)).isNull();
    }
    var x = a.serializationData();
    var y = b.serializationData();
    assertThat(y.prefix()).isEqualTo(x.prefix());
    assertThat(y.conflictPolicy()).isEqualTo(x.conflictPolicy());
    shape(x.artifacts(), y.artifacts(), forward, reverse);
    shape(x.symlinks(), y.symlinks(), forward, reverse);
    shape(x.rootSymlinks(), y.rootSymlinks(), forward, reverse);
    shape(x.cachedAllArtifacts(), y.cachedAllArtifacts(), forward, reverse);
  }

  private static void shape(
      Object a,
      Object b,
      IdentityHashMap<Object, Object> forward,
      IdentityHashMap<Object, Object> reverse) {
    if (!(a instanceof Object[]) && !(a instanceof NestedSet<?>) && !(a instanceof Artifact)) {
      assertThat(b).isEqualTo(a);
      return;
    }
    Object previous = forward.putIfAbsent(a, b);
    if (previous != null) {
      assertThat(b).isSameInstanceAs(previous);
      return;
    }
    assertThat(reverse.put(b, a)).isNull();
    if (a instanceof Object[] children) {
      Object[] decoded = (Object[]) b;
      assertThat(decoded.length).isEqualTo(children.length);
      for (int i = 0; i < children.length; i++) {
        shape(children[i], decoded[i], forward, reverse);
      }
    } else if (a instanceof NestedSet<?> set) {
      var decoded = (NestedSet<?>) b;
      assertThat(decoded.getOrder()).isEqualTo(set.getOrder());
      assertThat(decoded.getApproxDepth()).isEqualTo(set.getApproxDepth());
      assertThat(decoded.getOwner()).isEqualTo(set.getOwner());
      assertThat(decoded.getIndex()).isEqualTo(set.getIndex());
      shape(set.getChildren(), decoded.getChildren(), forward, reverse);
    } else {
      assertThat(b).isEqualTo(a);
      assertThat(((Artifact) b).getArtifactOwner()).isEqualTo(((Artifact) a).getArtifactOwner());
    }
  }
}
