// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSortedSet;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.Artifact.SourceArtifact;
import com.google.devtools.build.lib.actions.ArtifactOwner;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.cmdline.PackageIdentifier;
import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.collect.nestedset.NestedSet;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.packages.Package;
import com.google.devtools.build.lib.packages.PackageSpecification.PackageGroupContents;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.config.BuildConfigurationKey;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.Root;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.IdentityHashMap;
import java.util.Optional;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Structure and identity proofs for the finite local analysis DAG codec set. */
@RunWith(JUnit4.class)
public final class NativeAnalysisObjectCodecsTest {
  private static final String IMPLEMENTATION = "ab".repeat(32);
  private static final SerializationLimits LIMITS =
      new SerializationLimits(100000, 10000, 128, 65536, 1000000, 32L << 20);
  private final InMemoryFileSystem fileSystem = new InMemoryFileSystem(DigestHashFunction.SHA256);

  private NativeAnalysisObjectCodecs.Operation codecs() throws SerializationException {
    return NativeAnalysisObjectCodecs.create(
        fileSystem,
        new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), IMPLEMENTATION),
        LIMITS);
  }

  private record TypedSets(ImmutableList<NestedSet<?>> values) {}

  private NativeAnalysisObjectCodecs.Operation typedOperation(boolean checkWriter)
      throws SerializationException {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    NativeAnalysisObjectCodecs.addTo(
        registry, new NativeBuildOptionsCodec(ImmutableList.of(CoreOptions.class), IMPLEMENTATION));
    registry.add(
        NativeAnalysisObjectCodecs.typed(
            TypedSets.class,
            (c, value, out) -> {
              c.serialize(value.values(), out);
              if (checkWriter) {
                for (NestedSet<?> set : value.values()) {
                  NativeAnalysisObjectCodecs.checkedNestedSet(c, set, Artifact.class);
                }
              }
            },
            (c, in) -> {
              ImmutableList<?> values = NativeAnalysisObjectCodecs.read(c, in, ImmutableList.class);
              for (Object value : values) {
                if (!(value instanceof NestedSet<?> set)) {
                  throw NativeAnalysisObjectCodecs.invalid("Expected nested-set field");
                }
                NativeAnalysisObjectCodecs.checkedNestedSet(c, set, Artifact.class);
              }
              @SuppressWarnings("unchecked")
              ImmutableList<NestedSet<?>> typed = (ImmutableList<NestedSet<?>>) values;
              return new TypedSets(typed);
            }));
    return NativeAnalysisObjectCodecs.operation(registry.build(), fileSystem, LIMITS);
  }

  @Test
  public void repeatedTypedFieldsValidateBackingDagOnceAndEachFieldInConstantWork()
      throws Exception {
    for (int fields : new int[] {128, 512, 2048}) {
      var one = source("pkg/one", ArtifactOwner.NULL_OWNER);
      var two = source("pkg/two", ArtifactOwner.NULL_OWNER);
      NestedSet<Artifact> shared =
          NestedSet.forDeserialization(Order.STABLE_ORDER, 2, new Object[] {one, two}, null, 0);
      var input =
          new TypedSets(ImmutableList.copyOf(java.util.Collections.nCopies(fields, shared)));
      var bytes = new ByteArrayOutputStream();
      var writer = typedOperation(true);
      writer.serializeMemoizedToStream(input, bytes, 256);
      var reader = typedOperation(true);
      var restored = (TypedSets) reader.deserializeMemoized(bytes.toByteArray());
      for (NestedSet<?> set : restored.values()) {
        assertThat(set).isSameInstanceAs(restored.values().getFirst());
      }
      for (var operation : ImmutableList.of(writer, reader)) {
        assertThat(operation.dagSnapshot().arrays()).isEqualTo(1);
        assertThat(operation.dagSnapshot().elements()).isEqualTo(2);
        assertThat(operation.dagSnapshot().typedChecks()).isEqualTo(fields);
      }
    }
  }

  @Test
  public void memoizedNestedSetFieldsRejectWrongLeafTypesWithoutFlattening() throws Exception {
    var artifact = source("pkg/one", ArtifactOwner.NULL_OWNER);
    for (NestedSet<?> invalid :
        ImmutableList.of(
            NestedSetBuilder.create(Order.STABLE_ORDER, "wrong"),
            NestedSet.forDeserialization(
                Order.STABLE_ORDER,
                3,
                new Object[] {artifact, new Object[] {artifact, "wrong"}},
                null,
                0))) {
      var input = new TypedSets(ImmutableList.of(invalid, invalid));
      var output = new ByteArrayOutputStream();
      // A test-only producer skips its field contract; the trusted reader must enforce it.
      typedOperation(false).serializeMemoizedToStream(input, output, 256);
      assertThat(
              assertThrows(
                  SerializationException.class,
                  () -> typedOperation(true).deserializeMemoized(output.toByteArray())))
          .hasMessageThat()
          .contains("Unexpected native nested-set leaf type");
      assertThrows(
          SerializationException.class,
          () ->
              typedOperation(true)
                  .serializeMemoizedToStream(input, new ByteArrayOutputStream(), 256));
    }
  }

  @Test
  public void envelopeBodyCopyReservesItsOwnObjectAndBytesBeforeAllocation() throws Exception {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false).build();
    var exact =
        NativeAnalysisObjectCodecs.operation(
            registry, fileSystem, new SerializationLimits(3, 1, 1, 1, 1, 116));
    byte[] input = {9, 8, 1, 2, 3, 4};
    assertThat(exact.copyInput(input, 2)).isEqualTo(new byte[] {1, 2, 3, 4});
    assertThat(exact.snapshot().objects()).isEqualTo(3);
    assertThat(exact.snapshot().allocationBytes()).isEqualTo(116);
    var shortBudget =
        NativeAnalysisObjectCodecs.operation(
            registry, fileSystem, new SerializationLimits(3, 1, 1, 1, 1, 115));
    assertThrows(SerializationException.class, () -> shortBudget.copyInput(input, 2));
    assertThat(shortBudget.snapshot().allocationBytes()).isEqualTo(96);
    var used = codecs();
    used.deserializeMemoized(encode("value"));
    assertThrows(SerializationException.class, () -> used.copyInput(input, 2));
  }

  @Test
  public void mixedNestedSetDagPreservesWholeEnvelopeAliasingAndDistinctEqualOccurrences()
      throws Exception {
    ConfiguredTargetKey owner = key("//pkg:files");
    SourceArtifact one = source("pkg/a", owner);
    SourceArtifact equal = source("pkg/a", owner);
    SourceArtifact two = source("pkg/b", ArtifactOwner.NULL_OWNER);
    assertThat(one).isEqualTo(equal);
    assertThat(one).isNotSameInstanceAs(equal);
    Object[] shared = {one, two};
    Object[] independentEqual = {equal, two};
    Object[] left = {one, shared, independentEqual};
    Object[] right = {shared, two, independentEqual};
    Object[] top = {left, shared, right, shared, equal};
    NestedSet<Artifact> first = NestedSet.forDeserialization(Order.STABLE_ORDER, 4, top, owner, 17);
    NestedSet<Artifact> second = NestedSet.forDeserialization(Order.STABLE_ORDER, 3, left, null, 0);
    NestedSet<Artifact> equalWrapper =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 4, top, owner, 17);
    Object[] envelope = {first, second, one, equal, shared, equalWrapper, first};

    Object[] restored = (Object[]) codecs().deserializeMemoized(encode(envelope));
    var originals = new IdentityHashMap<Object, Object>();
    var decoded = new IdentityHashMap<Object, Object>();
    assertIdentityShape(envelope, restored, originals, decoded);
    NestedSet<?> root = (NestedSet<?>) restored[0];
    assertThat(root.getOwner()).isEqualTo(owner);
    assertThat(root.getIndex()).isEqualTo(17);
    assertThat(root.getApproxDepth()).isEqualTo(4);
    assertThat(root.toList()).containsExactly(one, two).inOrder();
    assertThat(restored[2]).isNotSameInstanceAs(restored[3]);
  }

  @Test
  public void repeatedFanoutCountsUniqueMemoNodesAndLinearSlots() throws Exception {
    Integer objects = null;
    Integer memo = null;
    for (int fanout : new int[] {128, 512, 2048, 4096}) {
      Object[] shared = {new String("a"), new String("b")};
      Object[] input = new Object[fanout];
      java.util.Arrays.fill(input, shared);
      var operation = codecs();
      Object[] result = (Object[]) operation.deserializeMemoized(encode(input));
      for (Object child : result) {
        assertThat(child).isSameInstanceAs(result[0]);
      }
      var measured = operation.snapshot();
      assertThat(measured.collectionEntries()).isEqualTo(fanout + 2L);
      if (objects == null) {
        objects = measured.objects();
        memo = measured.memoReservations();
      } else {
        assertThat(measured.objects()).isEqualTo(objects);
        assertThat(measured.memoReservations()).isEqualTo(memo);
      }
      assertThat(measured.memoReservations()).isEqualTo(4);
      assertThat(measured.allocationBytes()).isAtMost(8L * fanout + 1024);
    }
  }

  @Test
  public void nativeKeysAndOrdinaryArtifactsKeepFullConfigurationAndGeneratingOwner()
      throws Exception {
    BuildOptions options =
        BuildOptions.of(
            ImmutableList.of(CoreOptions.class),
            "--cpu=custom",
            "--define=name=value",
            "--action_env=INPUT=value");
    ConfiguredTargetKey owner =
        ConfiguredTargetKey.builder()
            .setLabel(Label.parseCanonical("//pkg:gen"))
            .setConfigurationKey(BuildConfigurationKey.create(options))
            .setExecutionPlatformLabel(Label.parseCanonical("//platform:exec"))
            .setShouldApplyRuleTransition(false)
            .build();
    ArtifactRoot output =
        ArtifactRoot.asDerivedRoot(
            fileSystem.getPath("/exec"),
            ArtifactRoot.RootType.OUTPUT,
            PathFragment.create("bazel-out/custom/bin"));
    DerivedArtifact first =
        DerivedArtifact.create(output, PathFragment.create("bazel-out/custom/bin/pkg/out"), owner);
    first.setGeneratingActionKey(ActionLookupData.createUnshareable(owner, 3));
    DerivedArtifact second = DerivedArtifact.create(output, first.getExecPath(), owner);
    second.setGeneratingActionKey(first.getGeneratingActionKey());
    Object[] restored =
        (Object[])
            codecs()
                .deserializeMemoized(
                    encode(new Object[] {owner, first, second, first.getGeneratingActionKey()}));
    ConfiguredTargetKey decodedOwner = (ConfiguredTargetKey) restored[0];
    DerivedArtifact decodedFirst = (DerivedArtifact) restored[1];
    DerivedArtifact decodedSecond = (DerivedArtifact) restored[2];
    assertThat(decodedOwner).isEqualTo(owner);
    assertThat(decodedOwner.getConfigurationKey().getOptions()).isEqualTo(options);
    assertThat(decodedFirst).isEqualTo(first);
    assertThat(decodedFirst).isNotSameInstanceAs(decodedSecond);
    assertThat(decodedFirst.getGeneratingActionKey()).isSameInstanceAs(restored[3]);
    assertThat(decodedSecond.getGeneratingActionKey()).isSameInstanceAs(restored[3]);
    assertThat(decodedFirst.getGeneratingActionKey().valueIsShareable()).isFalse();
  }

  @Test
  public void metadataVisibilityAndEmptyDagRestoreWithoutNormalization() throws Exception {
    Root root = Root.fromPath(fileSystem.getPath("/workspace"));
    PackageIdentifier pkg = PackageIdentifier.createInMainRepo("pkg");
    var metadata =
        new Package.Metadata(
            pkg,
            RootedPath.toRootedPath(root, PathFragment.create("pkg/BUILD")),
            Label.parseCanonical("//pkg:BUILD"),
            "workspace",
            RepositoryMapping.EMPTY,
            Optional.of("module"),
            Optional.empty(),
            Package.ConfigSettingVisibilityPolicy.DEFAULT_STANDARD,
            true,
            root);
    var visibility =
        new PackageGroupContents(
            ImmutableSet.of(pkg),
            ImmutableList.of(),
            false,
            ImmutableSet.of(),
            ImmutableList.of(pkg),
            true,
            false);
    NestedSet<Package.Metadata> packages =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 1, metadata, key("//pkg:files"), 2);
    Object[] source = {
      metadata, packages, visibility, root, NestedSetBuilder.emptySet(Order.LINK_ORDER)
    };
    Object[] result = (Object[]) codecs().deserializeMemoized(encode(source));
    assertThat(result[0]).isEqualTo(metadata);
    assertThat(((NestedSet<?>) result[1]).getChildren()).isSameInstanceAs(result[0]);
    assertThat(((Package.Metadata) result[0]).sourceRoot()).isSameInstanceAs(result[3]);
    assertThat(result[2]).isEqualTo(visibility);
    assertThat(((NestedSet<?>) result[4]).isEmpty()).isTrue();
    assertThat(((NestedSet<?>) result[4]).getOrder()).isEqualTo(Order.LINK_ORDER);
    RepositoryName invisible =
        RepositoryName.create("missing").toNonVisible(RepositoryName.MAIN, "; custom diagnostic");
    assertThat(codecs().deserializeMemoized(encode(invisible))).isEqualTo(invisible);
  }

  @Test
  public void originalArtifactsCollectAndFreshReaderUsesNoLiveValueTable() throws Exception {
    var detached = detachSource();
    GcFinalization.awaitClear(detached.original());
    SourceArtifact restored = (SourceArtifact) codecs().deserializeMemoized(detached.bytes());
    assertThat(restored.getExecPathString()).isEqualTo("pkg/detached");
    assertThat(restored.getArtifactOwner()).isEqualTo(key("//pkg:files"));
  }

  @Test
  public void warmNativeKeyInternerDefinesAnExplicitOptionsCanonicalizationBoundary()
      throws Exception {
    BuildOptions options = BuildOptions.of(ImmutableList.of(CoreOptions.class), "--cpu=warm");
    BuildConfigurationKey warm = BuildConfigurationKey.create(options);
    assertThat(warm.getOptions()).isSameInstanceAs(options);
    Object[] result = (Object[]) codecs().deserializeMemoized(encode(new Object[] {options, warm}));
    BuildOptions restoredOptions = (BuildOptions) result[0];
    BuildConfigurationKey restoredKey = (BuildConfigurationKey) result[1];
    assertThat(restoredOptions).isEqualTo(options);
    assertThat(restoredOptions).isNotSameInstanceAs(options);
    assertThat(restoredKey).isSameInstanceAs(warm);
    assertThat(restoredKey.getOptions()).isNotSameInstanceAs(restoredOptions);
    assertThat(restoredKey.getOptions()).isEqualTo(restoredOptions);
  }

  @Test
  public void malformedArrayLengthsRejectBeforeContainerAllocation() throws Exception {
    byte[] source = encode(new Object[] {"a", "b"});
    for (int length : new int[] {-1, Integer.MAX_VALUE, 65537}) {
      var in = CodedInputStream.newInstance(source);
      int tag = in.readUInt32();
      int unusedOriginalLength = in.readUInt32();
      assertThat(unusedOriginalLength).isEqualTo(2);
      var bytes = new ByteArrayOutputStream();
      var out = CodedOutputStream.newInstance(bytes);
      out.writeUInt32NoTag(tag);
      out.writeUInt32NoTag(length);
      out.writeRawBytes(source, in.getTotalBytesRead(), source.length - in.getTotalBytesRead());
      out.flush();
      var operation = codecs();
      long before = operation.snapshot().allocationBytes();
      assertThrows(
          SerializationException.class, () -> operation.deserializeMemoized(bytes.toByteArray()));
      assertThat(operation.snapshot().collectionEntries()).isEqualTo(0);
      assertThat(operation.snapshot().allocationBytes()).isEqualTo(before);
    }
  }

  @Test
  public void unsupportedShapesAndForeignFilesystemsFailExplicitly() throws Exception {
    assertThrows(SerializationException.class, () -> encode(new Object()));
    assertThrows(SerializationException.class, () -> encode(ImmutableSortedSet.of("a", "b")));
    var foreign = new InMemoryFileSystem(DigestHashFunction.SHA256);
    assertThrows(
        SerializationException.class, () -> encode(Root.fromPath(foreign.getPath("/other"))));
    NestedSet<?> malformed =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 0, new Object[] {"a", "b"}, null, 0);
    assertThrows(SerializationException.class, () -> encode(malformed));
    NestedSet<?> unsupportedOwner =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 1, "a", new Object(), 1);
    assertThrows(SerializationException.class, () -> encode(unsupportedOwner));
    Object[] cycle = new Object[2];
    cycle[0] = cycle;
    cycle[1] = "leaf";
    assertThrows(SerializationException.class, () -> encode(cycle));
  }

  @Test
  public void bottomUpMemoChainCannotHideActualDagDepthFromDecodeAdmission() throws Exception {
    int arrayTag = firstTag(encode(new Object[] {"leaf", "leaf"}));
    byte[] leaf = encode("leaf"); // First memo entry is the string, index zero.
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    int levels = 256;
    out.writeUInt32NoTag(arrayTag);
    out.writeUInt32NoTag(levels);
    for (int level = 0; level < levels; level++) {
      out.writeUInt32NoTag(arrayTag);
      out.writeUInt32NoTag(2);
      if (level == 0) {
        out.writeRawBytes(leaf);
      } else {
        out.writeUInt32NoTag(backreference(level));
      }
      out.writeUInt32NoTag(backreference(0));
      out.writeUInt32NoTag(backreference(level + 1));
    }
    out.writeUInt32NoTag(backreference(levels + 1));
    out.flush();
    var operation = codecs();
    assertThat(
            assertThrows(
                SerializationException.class,
                () -> operation.deserializeMemoized(bytes.toByteArray())))
        .hasMessageThat()
        .contains("Actual analysis DAG depth");
    // The forged record really did keep parser nesting shallow; array metadata finds the attack.
    assertThat(operation.snapshot().peakDepth()).isAtMost(3);
    assertThat(operation.snapshot().collectionEntries()).isAtMost(3L * levels);
  }

  @Test
  public void understatedDepthAndInternalSingletonArrayAreRejectedOnDecode() throws Exception {
    Object[] branch = {"a", "b"};
    var valid =
        NestedSet.forDeserialization(Order.STABLE_ORDER, 3, new Object[] {branch, "a"}, null, 0);
    byte[] source = encode(valid);
    var in = CodedInputStream.newInstance(source);
    int setTag = in.readUInt32();
    int order = in.readUInt32();
    assertThat(in.readUInt32()).isEqualTo(3);
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    out.writeUInt32NoTag(setTag);
    out.writeUInt32NoTag(order);
    out.writeUInt32NoTag(2);
    out.writeRawBytes(source, in.getTotalBytesRead(), source.length - in.getTotalBytesRead());
    out.flush();
    assertThat(
            assertThrows(
                SerializationException.class,
                () -> codecs().deserializeMemoized(bytes.toByteArray())))
        .hasMessageThat()
        .contains("understated depth");

    int arrayTag = firstTag(encode(branch));
    byte[] singletonBranch = encode(new Object[] {"leaf"});
    var singletonBytes = new ByteArrayOutputStream();
    out = CodedOutputStream.newInstance(singletonBytes);
    out.writeUInt32NoTag(setTag);
    out.writeUInt32NoTag(order);
    out.writeUInt32NoTag(3);
    out.writeUInt32NoTag(arrayTag);
    out.writeUInt32NoTag(2);
    out.writeRawBytes(singletonBranch); // leaf memo=0, singleton branch memo=1.
    out.writeUInt32NoTag(backreference(0));
    out.writeUInt32NoTag(backreference(2)); // Compound root.
    out.writeUInt32NoTag(0); // No owner.
    out.writeUInt32NoTag(0); // Ownerless index.
    out.writeUInt32NoTag(backreference(3)); // NestedSet itself.
    out.flush();
    assertThat(
            assertThrows(
                SerializationException.class,
                () -> codecs().deserializeMemoized(singletonBytes.toByteArray())))
        .hasMessageThat()
        .contains("Noncanonical nested-set DAG");
  }

  @Test
  public void recursiveHashContainersAreRejectedBeforeCollectionInsertion() throws Exception {
    int setTag = firstTag(encode(ImmutableSet.of("leaf")));
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    out.writeUInt32NoTag(setTag);
    out.writeUInt32NoTag(1);
    out.writeRawBytes(encode(ImmutableList.of("leaf")));
    out.writeUInt32NoTag(backreference(2));
    out.flush();
    assertThat(
            assertThrows(
                SerializationException.class,
                () -> codecs().deserializeMemoized(bytes.toByteArray())))
        .hasMessageThat()
        .contains("Unsupported recursive");
    assertThrows(
        SerializationException.class, () -> encode(ImmutableSet.of(ImmutableList.of("leaf"))));
  }

  @Test
  public void retainedOperationDoesNotKeepValidationArraysAndCannotBeReused() throws Exception {
    var detached = retainedOperation();
    GcFinalization.awaitClear(detached.original());
    assertThrows(
        SerializationException.class,
        () -> detached.operation().deserializeMemoized(detached.bytes()));
  }

  private record RetainedOperation(
      NativeAnalysisObjectCodecs.Operation operation,
      byte[] bytes,
      WeakReference<Object[]> original) {}

  private RetainedOperation retainedOperation() throws Exception {
    var operation = codecs();
    Object[] value = {"first", "second"};
    var bytes = new ByteArrayOutputStream();
    operation.serializeMemoizedToStream(value, bytes, 256);
    return new RetainedOperation(operation, bytes.toByteArray(), new WeakReference<>(value));
  }

  private static int firstTag(byte[] bytes) throws Exception {
    return CodedInputStream.newInstance(bytes).readUInt32();
  }

  private static int backreference(int index) {
    // Native WireType is package-private; its three low bits encode BACKREFERENCE=2.
    return (index << 3) | 2;
  }

  private byte[] encode(Object value) throws Exception {
    var output = new ByteArrayOutputStream();
    codecs().serializeMemoizedToStream(value, output, 256);
    return output.toByteArray();
  }

  private SourceArtifact source(String path, ArtifactOwner owner) {
    return new SourceArtifact(
        ArtifactRoot.asSourceRoot(Root.fromPath(fileSystem.getPath("/workspace"))),
        PathFragment.create(path),
        owner);
  }

  private static ConfiguredTargetKey key(String label) throws Exception {
    return ConfiguredTargetKey.builder().setLabel(Label.parseCanonical(label)).build();
  }

  private record Detached(byte[] bytes, WeakReference<SourceArtifact> original) {}

  private Detached detachSource() throws Exception {
    SourceArtifact source = source("pkg/detached", key("//pkg:files"));
    return new Detached(encode(source), new WeakReference<>(source));
  }

  private static void assertIdentityShape(
      Object original,
      Object restored,
      IdentityHashMap<Object, Object> originals,
      IdentityHashMap<Object, Object> decoded) {
    if (!(original instanceof Object[])
        && !(original instanceof NestedSet<?>)
        && !(original instanceof Artifact)) {
      assertThat(restored).isEqualTo(original);
      return;
    }
    Object existing = originals.putIfAbsent(original, restored);
    if (existing != null) {
      assertThat(restored).isSameInstanceAs(existing);
      return;
    }
    assertThat(decoded.put(restored, original)).isNull();
    assertThat(restored).isNotSameInstanceAs(original);
    if (original instanceof Object[] array) {
      Object[] target = (Object[]) restored;
      assertThat(target.length).isEqualTo(array.length);
      for (int i = 0; i < array.length; i++) {
        assertIdentityShape(array[i], target[i], originals, decoded);
      }
    } else if (original instanceof NestedSet<?> set) {
      NestedSet<?> target = (NestedSet<?>) restored;
      assertThat(target.getOrder()).isEqualTo(set.getOrder());
      assertThat(target.getApproxDepth()).isEqualTo(set.getApproxDepth());
      assertThat(target.getOwner()).isEqualTo(set.getOwner());
      assertThat(target.getIndex()).isEqualTo(set.getIndex());
      assertIdentityShape(set.getChildren(), target.getChildren(), originals, decoded);
    } else {
      assertThat(restored).isEqualTo(original);
    }
  }
}
