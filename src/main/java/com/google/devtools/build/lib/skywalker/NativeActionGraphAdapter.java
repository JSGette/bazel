// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Candidate;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.CandidateKey;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphOwner;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.GraphRecord;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValueOwner;
import com.google.devtools.build.skyframe.DiskBackedProcessableGraph.ExternalValues;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValueReference;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

/**
 * Explicit same-runtime action payload bridge for the experimental disk graph. This adapter owns no
 * handle table. Graph rows carry bounded descriptors; the pager/store own payload lifetimes.
 */
public final class NativeActionGraphAdapter implements ExternalValues {
  private static final int MAGIC = 0x53574131;
  private static final int MAX_DESCRIPTOR_BYTES = 8192;
  private final SkyWalkerActionValuePager pager;

  public NativeActionGraphAdapter(SkyWalkerActionValuePager pager) {
    this.pager = java.util.Objects.requireNonNull(pager);
  }

  @Override
  public UUID runtimeEpoch() {
    return pager.runtimeEpoch();
  }

  @Override
  public void bindGraphDatabase(UUID graphDatabaseId) {
    pager.bindGraphDatabase(graphDatabaseId);
  }

  @Override
  public String formatId() {
    return "native-action-graph-descriptor-v1:" + runtimeEpoch();
  }

  @Override
  public boolean supports(SkyKey key, SkyValueReference reference) {
    return key instanceof ActionLookupData
        && reference instanceof SkyWalkerActionValuePager.Handle handle
        && key.equals(handle.key());
  }

  @Override
  public ListenableFuture<byte[]> retain(
      SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
    if (!supports(key, reference)) {
      return Futures.immediateFailedFuture(new IOException("Unsupported native action reference"));
    }
    return Futures.nonCancellationPropagating(
        Futures.transformAsync(
            pager.retainForGraph((SkyWalkerActionValuePager.Handle) reference, owner(owner)),
            record -> {
              try {
                return Futures.immediateFuture(encode(record));
              } catch (IOException e) {
                return Futures.immediateFailedFuture(e);
              }
            },
            MoreExecutors.directExecutor()));
  }

  @Override
  public ListenableFuture<SkyValueReference> restore(
      SkyKey key, ExternalValueOwner owner, byte[] descriptor) {
    try {
      if (!(key instanceof ActionLookupData action)) {
        throw new IOException("Graph descriptor is not bound to a native action key");
      }
      GraphRecord record = decode(owner, descriptor);
      return Futures.nonCancellationPropagating(
          Futures.transform(
              pager.restoreFromGraph(action, owner(owner), record),
              handle -> (SkyValueReference) handle,
              MoreExecutors.directExecutor()));
    } catch (IOException | IllegalArgumentException e) {
      return Futures.immediateFailedFuture(e);
    }
  }

  @Override
  public ListenableFuture<Void> releaseRestored(SkyValueReference reference) {
    if (!(reference instanceof SkyWalkerActionValuePager.Handle handle)) {
      return Futures.immediateFailedFuture(
          new IOException("Unsupported restored action reference"));
    }
    try {
      // The graph gates all decoded leases and hydration uses before this call. With no readers,
      // Handle.close synchronously runs Retention and releases the store pin. Candidate collection
      // may be queued later; it is distinct from this independent read-pin lifetime.
      handle.close();
      return Futures.immediateVoidFuture();
    } catch (RuntimeException e) {
      return Futures.immediateFailedFuture(e);
    }
  }

  @Override
  public ListenableFuture<Void> release(ExternalValueOwner owner, byte[] descriptor) {
    try {
      return Futures.nonCancellationPropagating(
          Futures.transform(
              pager.releaseFromGraph(decode(owner, descriptor)),
              unused -> null,
              MoreExecutors.directExecutor()));
    } catch (IOException | IllegalArgumentException e) {
      return Futures.immediateFailedFuture(e);
    }
  }

  @Override
  public ListenableFuture<Void> discard(
      SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
    if (!supports(key, reference)) {
      return Futures.immediateFailedFuture(new IOException("Unsupported native action reference"));
    }
    return pager.discardForGraph((SkyWalkerActionValuePager.Handle) reference, owner(owner));
  }

  @Override
  public void published(SkyKey key, ExternalValueOwner owner, SkyValueReference reference) {
    if (!supports(key, reference) || !runtimeEpoch().equals(owner.runtimeEpoch())) {
      throw new IllegalArgumentException("Published native action graph identity mismatch");
    }
    var handle = (SkyWalkerActionValuePager.Handle) reference;
    pager.detachRegistration(handle.key(), handle.generation());
  }

  private static GraphOwner owner(ExternalValueOwner owner) {
    return new GraphOwner(owner.runtimeEpoch(), owner.nodeIncarnation(), owner.valueGeneration());
  }

  static byte[] encode(GraphRecord record) throws IOException {
    var bounded = new BoundedOutput();
    var out = new DataOutputStream(bounded);
    out.writeInt(MAGIC);
    out.writeLong(record.owner().runtimeEpoch().getMostSignificantBits());
    out.writeLong(record.owner().runtimeEpoch().getLeastSignificantBits());
    out.writeLong(record.owner().nodeIncarnation());
    out.writeLong(record.owner().valueGeneration());
    writeText(out, record.candidate().key().semanticKey());
    writeText(out, record.candidate().key().snapshot());
    writeText(out, record.candidate().key().codec());
    writeText(out, record.candidate().value().hex());
    writeText(out, record.candidate().certificate().hex());
    writeText(out, record.nativeKey().hex());
    out.writeInt(record.encodedBytes());
    return Arrays.copyOf(bounded.bytes, bounded.size);
  }

  private GraphRecord decode(ExternalValueOwner expected, byte[] bytes) throws IOException {
    if (bytes.length > MAX_DESCRIPTOR_BYTES || !runtimeEpoch().equals(expected.runtimeEpoch())) {
      throw new IOException("Native action graph descriptor runtime or size mismatch");
    }
    var in = new DataInputStream(new ByteArrayInputStream(bytes));
    if (in.readInt() != MAGIC) {
      throw new IOException("Unknown native action graph descriptor format");
    }
    GraphOwner actual =
        new GraphOwner(new UUID(in.readLong(), in.readLong()), in.readLong(), in.readLong());
    if (!actual.equals(owner(expected))) {
      throw new IOException("Native action graph descriptor owner mismatch");
    }
    var candidateKey = new CandidateKey(readText(in), readText(in), readText(in));
    var record =
        new GraphRecord(
            actual,
            new Candidate(candidateKey, new Digest(readText(in)), new Digest(readText(in))),
            new Digest(readText(in)),
            in.readInt());
    if (in.available() != 0 || !Arrays.equals(bytes, encode(record))) {
      throw new IOException("Noncanonical native action graph descriptor");
    }
    return record;
  }

  private static void writeText(DataOutputStream out, String text) throws IOException {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > 4096) {
      throw new IOException("Native action descriptor field is too large");
    }
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static String readText(DataInputStream in) throws IOException {
    int size = in.readInt();
    if (size < 0 || size > 4096 || size > in.available()) {
      throw new IOException("Invalid native action descriptor field size");
    }
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(in.readNBytes(size)))
          .toString();
    } catch (CharacterCodingException e) {
      throw new IOException("Invalid native action descriptor text", e);
    }
  }

  private static final class BoundedOutput extends OutputStream {
    private final byte[] bytes = new byte[MAX_DESCRIPTOR_BYTES];
    private int size;

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Native action graph descriptor is too large");
      }
      bytes[size++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int length) throws IOException {
      java.util.Objects.checkFromIndexSize(offset, length, source.length);
      if (length > bytes.length - size) {
        throw new IOException("Native action graph descriptor is too large");
      }
      System.arraycopy(source, offset, bytes, size, length);
      size += length;
    }
  }
}
