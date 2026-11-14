// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe.serialization;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Admission gates use allocation/codec counters rather than wall-clock or heap sampling. */
@RunWith(JUnit4.class)
public final class SerializationLimitsTest {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(10000, 10000, 64, 5000, 100000, 1 << 20);

  @Test
  public void wholeEnvelopeMemoPreservesSharedAndEqualButDistinctObjectsAndArrays()
      throws Exception {
    var arrays = new ArraysCodec();
    var atoms = new AtomCodec();
    var codecs = codecs(arrays, atoms);
    var shared = new Atom(7);
    var distinct = new Atom(7);
    Object[] diamond = {shared, distinct};
    Object[] root = {diamond, diamond, shared};
    var writer = LIMITS.newAdmission();
    byte[] bytes = encode(codecs, root, writer);
    var reader = LIMITS.newAdmission();
    var decoded = (Object[]) codecs.deserializeMemoized(bytes, reader);
    assertThat(decoded).isNotSameInstanceAs(root);
    assertThat(decoded[0]).isSameInstanceAs(decoded[1]);
    Object[] branch = (Object[]) decoded[0];
    assertThat(branch[0]).isSameInstanceAs(decoded[2]);
    assertThat(branch[0]).isEqualTo(branch[1]);
    assertThat(branch[0]).isNotSameInstanceAs(branch[1]);
    assertThat(arrays.allocations.get()).isEqualTo(2);
    assertThat(atoms.decodes.get()).isEqualTo(2);
    assertThat(reader.snapshot().memoReservations()).isEqualTo(4);
    assertThat(reader.snapshot().collectionEntries()).isEqualTo(5);
    assertThat(writer.snapshot().memoReservations()).isEqualTo(4);
  }

  @Test
  public void sharedFanoutUsesOneMemoPerObjectAt128512And2048() throws Exception {
    for (int size : new int[] {128, 512, 2048}) {
      var arrays = new ArraysCodec();
      var atoms = new AtomCodec();
      var codecs = codecs(arrays, atoms);
      Object[] root = new Object[size];
      java.util.Arrays.fill(root, new Atom(9));
      var writer = LIMITS.newAdmission();
      byte[] bytes = encode(codecs, root, writer);
      var reader = LIMITS.newAdmission();
      Object[] decoded = (Object[]) codecs.deserializeMemoized(bytes, reader);
      for (Object item : decoded) {
        assertThat(item).isSameInstanceAs(decoded[0]);
      }
      assertThat(reader.snapshot().memoReservations()).isEqualTo(2);
      assertThat(reader.snapshot().objects()).isEqualTo(3); // Array codec + storage + atom.
      assertThat(reader.snapshot().collectionEntries()).isEqualTo(size);
      assertThat(arrays.allocations.get()).isEqualTo(1);
      assertThat(atoms.decodes.get()).isEqualTo(1);
    }
  }

  @Test
  public void memoAndObjectLimitsRejectNextCodecBeforeItsBodyAllocates() throws Exception {
    var arrays = new ArraysCodec();
    var atoms = new AtomCodec();
    var codecs = codecs(arrays, atoms);
    Object[] root = {new Atom(1)};
    byte[] bytes = encode(codecs, root, LIMITS.newAdmission());
    atoms.encodes.set(0);
    var memoLimit = new SerializationLimits(100, 1, 16, 10, 10, 4096);
    assertThrows(
        SerializationException.class, () -> encode(codecs, root, memoLimit.newAdmission()));
    assertThat(atoms.encodes.get()).isEqualTo(0);
    assertThrows(
        SerializationException.class,
        () -> codecs.deserializeMemoized(bytes, memoLimit.newAdmission()));
    assertThat(atoms.decodes.get()).isEqualTo(0);
    var objectLimit = new SerializationLimits(2, 100, 16, 10, 10, 4096);
    assertThrows(
        SerializationException.class,
        () -> codecs.deserializeMemoized(bytes, objectLimit.newAdmission()));
    assertThat(atoms.decodes.get()).isEqualTo(0);
  }

  @Test
  public void explicitLeafPathUsesTheSameAdmissionBeforeCallingItsCodec() throws Exception {
    var leaf = new AtomLeafCodec();
    var codecs = codecs(new LeafHolderCodec(leaf));
    var value = new LeafHolder(new Atom(4));
    byte[] bytes = encode(codecs, value, LIMITS.newAdmission());
    leaf.encodes.set(0);
    var limited = new SerializationLimits(10, 1, 10, 10, 10, 4096);
    assertThrows(SerializationException.class, () -> encode(codecs, value, limited.newAdmission()));
    assertThat(leaf.encodes.get()).isEqualTo(0);
    assertThrows(
        SerializationException.class,
        () -> codecs.deserializeMemoized(bytes, limited.newAdmission()));
    assertThat(leaf.decodes.get()).isEqualTo(0);
    var decoded = (LeafHolder) codecs.deserializeMemoized(bytes, LIMITS.newAdmission());
    assertThat(decoded.value()).isEqualTo(value.value());
  }

  @Test
  public void depthBoundsBothReaderAndWriterAndRejectsAfterMemoCycle() throws Exception {
    var nodes = new AfterNodeCodec();
    var codecs = codecs(nodes);
    AfterNode root = null;
    for (int i = 0; i < 20; i++) {
      root = new AfterNode(root);
    }
    AfterNode chain = root;
    byte[] bytes = encode(codecs, chain, LIMITS.newAdmission());
    nodes.encodes.set(0);
    var limited = new SerializationLimits(100, 100, 8, 10, 10, 4096);
    var writer = limited.newAdmission();
    assertThrows(SerializationException.class, () -> encode(codecs, chain, writer));
    assertThat(nodes.encodes.get()).isEqualTo(8);
    assertThat(writer.snapshot().peakDepth()).isEqualTo(8);
    var reader = limited.newAdmission();
    assertThrows(SerializationException.class, () -> codecs.deserializeMemoized(bytes, reader));
    assertThat(nodes.decodes.get()).isEqualTo(8);
    assertThat(nodes.allocations.get()).isEqualTo(0);
    assertThat(reader.snapshot().peakDepth()).isEqualTo(8);
    var cycle = new AfterNode(null);
    cycle.next = cycle;
    nodes.encodes.set(0);
    assertThrows(SerializationException.class, () -> encode(codecs, cycle, limited.newAdmission()));
    assertThat(nodes.encodes.get()).isEqualTo(8);
  }

  @Test
  public void beforeMemoCycleUsesOneAdmittedObjectInsteadOfRecursing() throws Exception {
    var arrays = new ArraysCodec();
    var codecs = codecs(arrays);
    Object[] root = new Object[1];
    root[0] = root;
    byte[] bytes = encode(codecs, root, LIMITS.newAdmission());
    var reader = LIMITS.newAdmission();
    Object[] restored = (Object[]) codecs.deserializeMemoized(bytes, reader);
    assertThat(restored[0]).isSameInstanceAs(restored);
    assertThat(reader.snapshot().memoReservations()).isEqualTo(1);
    assertThat(reader.snapshot().peakDepth()).isEqualTo(1);
  }

  @Test
  public void malformedAndOverBudgetCollectionsFailBeforeBackingArrayAllocation() throws Exception {
    var arrays = new ArraysCodec();
    var codecs = codecs(arrays);
    int tag =
        codecs
            .getSerializationContextForTesting()
            .getCodecRegistry()
            .getCodecDescriptorForObject(new Object[0])
            .getTypedTagNumber();
    for (int length : new int[] {-1, Integer.MAX_VALUE, 5001, 1}) {
      byte[] bytes =
          wire(
              out -> {
                out.writeUInt32NoTag(tag);
                out.writeInt32NoTag(length);
              });
      assertThrows(
          SerializationException.class,
          () -> codecs.deserializeMemoized(bytes, LIMITS.newAdmission()));
      assertThat(arrays.allocations.get()).isEqualTo(0);
    }
    byte[] valid = encode(codecs, new Object[2], LIMITS.newAdmission());
    var tooSmall = new SerializationLimits(100, 100, 16, 1, 100, 4096);
    assertThrows(
        SerializationException.class,
        () -> codecs.deserializeMemoized(valid, tooSmall.newAdmission()));
    assertThat(arrays.allocations.get()).isEqualTo(0);
  }

  @Test
  public void collectionArithmeticIsCheckedAndFailedAdmissionCannotBeReused() throws Exception {
    var limit = new SerializationLimits(10, 10, 10, 10, 10, Long.MAX_VALUE);
    var admission = limit.newAdmission();
    assertThrows(
        SerializationException.class,
        () -> admission.reserveCollection(2, Integer.MAX_VALUE, Long.MAX_VALUE));
    assertThat(admission.snapshot().allocationBytes()).isEqualTo(0);
    assertThat(admission.snapshot().collectionEntries()).isEqualTo(0);
    assertThrows(SerializationException.class, () -> admission.reserveBytes(0));
    var exact = new SerializationLimits(2, 2, 2, 2, 2, 32).newAdmission();
    exact.reserveCollection(2, 8, 16);
    assertThat(exact.snapshot().allocationBytes()).isEqualTo(32);
    assertThrows(SerializationException.class, () -> exact.reserveBytes(1));
  }

  @Test
  public void malformedMemoIndicesAndWireTypesNeverGrowTheMemoTable() throws Exception {
    var nodes = new AfterNodeCodec();
    var codecs = codecs(nodes);
    int nodeTag =
        codecs
            .getSerializationContextForTesting()
            .getCodecRegistry()
            .getCodecDescriptorForObject(new AfterNode(null))
            .getTypedTagNumber();
    for (int tag : new int[] {-6, WireType.Backreference.INSTANCE.getTypedTagNumber(8), 1}) {
      byte[] bytes =
          wire(
              out -> {
                out.writeUInt32NoTag(nodeTag);
                out.writeUInt32NoTag(0);
                out.writeUInt32NoTag(tag);
              });
      var admission = LIMITS.newAdmission();
      assertThrows(
          SerializationException.class, () -> codecs.deserializeMemoized(bytes, admission));
      assertThat(admission.snapshot().memoReservations()).isEqualTo(1);
    }
    nodes.decodes.set(0);
    for (int tag : new int[] {-6, WireType.Backreference.INSTANCE.getTypedTagNumber(0)}) {
      byte[] bytes = wire(out -> out.writeUInt32NoTag(tag));
      assertThrows(
          SerializationException.class,
          () -> codecs.deserializeMemoized(bytes, LIMITS.newAdmission()));
      assertThat(nodes.decodes.get()).isEqualTo(0);
    }
  }

  @Test
  public void boundedContextsCannotForkOrShareAnAdmissionAcrossOperations() throws Exception {
    var codecs = codecs(new ForkCodec());
    assertThrows(
        UnsupportedOperationException.class,
        () -> encode(codecs, new Fork(), LIMITS.newAdmission()));
    byte[] unbounded = codecs.serializeMemoizedToBytes(new Fork(), 32, 32, null);
    assertThrows(
        UnsupportedOperationException.class,
        () -> codecs.deserializeMemoized(unbounded, LIMITS.newAdmission()));
    assertThat(codecs.deserializeMemoized(unbounded)).isInstanceOf(Fork.class);
    var atoms = codecs(new AtomCodec());
    var admission = LIMITS.newAdmission();
    byte[] bytes = encode(atoms, new Atom(1), admission);
    assertThrows(SerializationException.class, () -> atoms.deserializeMemoized(bytes, admission));
  }

  private static ObjectCodecs codecs(ObjectCodec<?>... codecs) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    for (var codec : codecs) {
      registry.add(codec);
    }
    return new ObjectCodecs(registry.build());
  }

  private static byte[] encode(
      ObjectCodecs codecs, Object value, SerializationLimits.Admission admission)
      throws SerializationException {
    var out = new ByteArrayOutputStream();
    codecs.serializeMemoizedToStream(value, out, 32, admission);
    return out.toByteArray();
  }

  private interface WireWriter {
    void write(CodedOutputStream output) throws IOException;
  }

  private static byte[] wire(WireWriter writer) throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = CodedOutputStream.newInstance(bytes);
    writer.write(out);
    out.flush();
    return bytes.toByteArray();
  }

  private record Atom(int value) {}

  private static final class AtomCodec implements ObjectCodec<Atom> {
    final AtomicInteger encodes = new AtomicInteger();
    final AtomicInteger decodes = new AtomicInteger();

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<Atom> getEncodedClass() {
      return Atom.class;
    }

    @Override
    public void serialize(SerializationContext context, Atom value, CodedOutputStream out)
        throws IOException {
      encodes.incrementAndGet();
      out.writeInt32NoTag(value.value());
    }

    @Override
    public Atom deserialize(DeserializationContext context, CodedInputStream in)
        throws IOException {
      decodes.incrementAndGet();
      return new Atom(in.readInt32());
    }
  }

  private static final class ArraysCodec implements ObjectCodec<Object[]> {
    final AtomicInteger allocations = new AtomicInteger();

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<Object[]> getEncodedClass() {
      return Object[].class;
    }

    @Override
    public MemoizationTiming getMemoizationTiming() {
      return MemoizationTiming.BEFORE;
    }

    @Override
    public void serialize(SerializationContext context, Object[] value, CodedOutputStream out)
        throws IOException, SerializationException {
      context
          .getDependency(SerializationLimits.Admission.class)
          .reserveCollection(value.length, 8, 16);
      out.writeInt32NoTag(value.length);
      for (Object child : value) {
        context.serialize(child, out);
      }
    }

    @Override
    public Object[] deserialize(DeserializationContext context, CodedInputStream in)
        throws IOException, SerializationException {
      int length = in.readInt32();
      // Every child requires at least one tag byte. This check precedes any allocation.
      if (length < 0 || length > in.getBytesUntilLimit()) {
        throw new SerializationException("Invalid bounded array length");
      }
      context.getDependency(SerializationLimits.Admission.class).reserveCollection(length, 8, 16);
      allocations.incrementAndGet();
      Object[] value = new Object[length];
      context.registerInitialValue(value);
      for (int i = 0; i < length; i++) {
        value[i] = context.deserialize(in);
      }
      return value;
    }
  }

  private static final class AfterNode {
    private AfterNode next;

    AfterNode(AfterNode next) {
      this.next = next;
    }
  }

  private static final class AfterNodeCodec implements ObjectCodec<AfterNode> {
    final AtomicInteger encodes = new AtomicInteger();
    final AtomicInteger decodes = new AtomicInteger();
    final AtomicInteger allocations = new AtomicInteger();

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<AfterNode> getEncodedClass() {
      return AfterNode.class;
    }

    @Override
    public void serialize(SerializationContext context, AfterNode value, CodedOutputStream out)
        throws IOException, SerializationException {
      encodes.incrementAndGet();
      context.serialize(value.next, out);
    }

    @Override
    public AfterNode deserialize(DeserializationContext context, CodedInputStream in)
        throws IOException, SerializationException {
      decodes.incrementAndGet();
      AfterNode next = context.deserialize(in);
      allocations.incrementAndGet();
      return new AfterNode(next);
    }
  }

  private static final class Fork {}

  private static final class ForkCodec implements ObjectCodec<Fork> {
    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<Fork> getEncodedClass() {
      return Fork.class;
    }

    @Override
    public void serialize(SerializationContext context, Fork value, CodedOutputStream out) {
      assertThat(context.getFreshContext()).isNotNull();
    }

    @Override
    public Fork deserialize(DeserializationContext context, CodedInputStream in) {
      assertThat(context.getFreshContext()).isNotNull();
      return new Fork();
    }
  }

  private record LeafHolder(Atom value) {}

  private static final class AtomLeafCodec extends LeafObjectCodec<Atom> {
    final AtomicInteger encodes = new AtomicInteger();
    final AtomicInteger decodes = new AtomicInteger();

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<Atom> getEncodedClass() {
      return Atom.class;
    }

    @Override
    public void serialize(LeafSerializationContext context, Atom value, CodedOutputStream out)
        throws IOException {
      encodes.incrementAndGet();
      out.writeInt32NoTag(value.value());
    }

    @Override
    public Atom deserialize(LeafDeserializationContext context, CodedInputStream in)
        throws IOException {
      decodes.incrementAndGet();
      return new Atom(in.readInt32());
    }
  }

  private static final class LeafHolderCodec implements ObjectCodec<LeafHolder> {
    private final AtomLeafCodec leaf;

    LeafHolderCodec(AtomLeafCodec leaf) {
      this.leaf = leaf;
    }

    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<LeafHolder> getEncodedClass() {
      return LeafHolder.class;
    }

    @Override
    public void serialize(SerializationContext context, LeafHolder value, CodedOutputStream out)
        throws IOException, SerializationException {
      context.serializeLeaf(value.value(), leaf, out);
    }

    @Override
    public LeafHolder deserialize(DeserializationContext context, CodedInputStream in)
        throws IOException, SerializationException {
      return new LeafHolder(context.deserializeLeaf(in, leaf));
    }
  }
}
