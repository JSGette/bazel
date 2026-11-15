// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.skyframe.DiskBackedProcessableGraph;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.ValueWithMetadata;
import com.google.devtools.build.skyframe.Version;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Command-local opaque handles for exact native objects, with finite charged registry admission.
 *
 * <p>This deliberately retains the original objects. It serializes neither their native closure nor
 * their contents, and cannot be reopened or adopted by another codec instance. Pin weights and
 * registry-control allowances are declared accounting units, not measured transitive Java heap.
 * There is no serialization fallback: an exhausted quota, wrong handle, or reference value fails.
 */
public final class BoundedOpaqueGraphCodec
    implements DiskBackedProcessableGraph.Codec, AutoCloseable {
  public static final int HANDLE_BYTES = 44;
  private static final int MAGIC = 0x534f4731; // SOG1
  private static final long CONTROL_BYTES_PER_SLOT = 256;
  private static final long FIXED_CONTROL_BYTES = 4096;
  private final UUID epoch = UUID.randomUUID();
  private final ByteBudget budget;
  private final Limits limits;
  private final ByteBudget.Lease control;
  private final Table<SkyKey> representatives;
  private final Table<SkyKey> identities;
  private final Table<SkyValue> values;
  private final Table<Version> versions;
  private boolean closed;
  private long rejections;

  public record Limits(int keyRepresentatives, int keyIdentities, int values, int versions) {
    public Limits {
      for (int count : new int[] {keyRepresentatives, keyIdentities, values, versions}) {
        if (count <= 0 || count > 65536) {
          throw new IllegalArgumentException("Opaque graph registry limits must be in [1, 65536]");
        }
      }
    }
  }

  public record Snapshot(
      UUID epoch,
      Limits limits,
      long declaredRegistryBudgetBytes,
      int keyRepresentatives,
      int keyIdentities,
      int values,
      int versions,
      long declaredControlBytes,
      long declaredPinBytes,
      long capacityRejections,
      boolean closed) {}

  public BoundedOpaqueGraphCodec(ByteBudget budget, Limits limits) throws IOException {
    this.budget = budget;
    this.limits = limits;
    long slots =
        (long) limits.keyRepresentatives()
            + limits.keyIdentities()
            + limits.values()
            + limits.versions();
    long bytes = FIXED_CONTROL_BYTES + CONTROL_BYTES_PER_SLOT * slots;
    if (bytes > budget.snapshot().limitBytes() || (control = budget.tryAcquire(bytes)) == null) {
      throw new IOException(
          "Opaque graph registry control exceeds its declared working-set budget");
    }
    // Reserve the complete table/control allowance before allocating fixed-capacity containers.
    // Native closures remain separately unmeasured even though their declared pins are charged.
    try {
      representatives = new Table<>(1, limits.keyRepresentatives(), 512, true);
      identities = new Table<>(2, limits.keyIdentities(), 512, false);
      values = new Table<>(3, limits.values(), 2048, true);
      versions = new Table<>(4, limits.versions(), 64, true);
    } catch (RuntimeException | Error failure) {
      control.close();
      throw failure;
    }
  }

  public UUID epoch() {
    return epoch;
  }

  @Override
  public String formatId() {
    return "command-opaque-native-v1:" + epoch;
  }

  @Override
  public synchronized byte[] encodeKey(SkyKey key, int limit) throws IOException {
    return encode(representatives, key, limit);
  }

  @Override
  public synchronized byte[] encodeKeyIdentity(SkyKey key, int limit) throws IOException {
    return encode(identities, key, limit);
  }

  @Override
  public synchronized SkyKey decodeKey(byte[] bytes) throws IOException {
    return decode(representatives, bytes);
  }

  @Override
  public synchronized byte[] encodeValue(SkyValue value, int limit) throws IOException {
    checkOpen();
    if (ValueWithMetadata.justValue(value) instanceof SkyValueReference) {
      throw new IOException("Opaque command graph does not transport SkyValueReference payloads");
    }
    return encode(values, value, limit);
  }

  @Override
  public synchronized SkyValue decodeValue(byte[] bytes) throws IOException {
    return decode(values, bytes);
  }

  @Override
  public synchronized byte[] encodeVersion(Version version, int limit) throws IOException {
    return encode(versions, version, limit);
  }

  @Override
  public synchronized Version decodeVersion(byte[] bytes) throws IOException {
    return decode(versions, bytes);
  }

  private <T> byte[] encode(Table<T> table, T value, int limit) throws IOException {
    checkOpen();
    if (value == null || limit < HANDLE_BYTES) {
      throw new IOException("Invalid or oversized opaque graph handle");
    }
    Slot<T> slot = table.index.get(value);
    if (slot == null) {
      if (table.slots.size() >= table.maximum) {
        rejections++;
        throw new IOException("Opaque graph registry count limit reached for kind " + table.kind);
      }
      ByteBudget.Lease pin = budget.tryAcquire(table.pinBytes);
      if (pin == null) {
        rejections++;
        throw new IOException("Opaque graph declared native pins exceed the working-set budget");
      }
      slot = new Slot<>(value, table.slots.size(), UUID.randomUUID(), pin);
      try {
        table.index.put(value, slot);
        table.slots.add(slot);
      } catch (RuntimeException | Error failure) {
        table.index.remove(value);
        pin.close();
        throw failure;
      }
    }
    return ByteBuffer.allocate(HANDLE_BYTES)
        .putInt(MAGIC)
        .putLong(epoch.getMostSignificantBits())
        .putLong(epoch.getLeastSignificantBits())
        .putInt(table.kind)
        .putInt(slot.index)
        .putLong(slot.nonce.getMostSignificantBits())
        .putLong(slot.nonce.getLeastSignificantBits())
        .array();
  }

  private <T> T decode(Table<T> table, byte[] bytes) throws IOException {
    checkOpen();
    if (bytes == null || bytes.length != HANDLE_BYTES) {
      throw new IOException("Malformed opaque graph handle length");
    }
    var in = ByteBuffer.wrap(bytes);
    if (in.getInt() != MAGIC
        || in.getLong() != epoch.getMostSignificantBits()
        || in.getLong() != epoch.getLeastSignificantBits()
        || in.getInt() != table.kind) {
      throw new IOException("Wrong opaque graph session or handle kind");
    }
    int index = in.getInt();
    if (index < 0 || index >= table.slots.size()) {
      throw new IOException("Unknown opaque graph handle");
    }
    Slot<T> slot = table.slots.get(index);
    if (in.getLong() != slot.nonce.getMostSignificantBits()
        || in.getLong() != slot.nonce.getLeastSignificantBits()) {
      throw new IOException("Opaque graph handle does not match its admitted native identity");
    }
    return slot.value;
  }

  private void checkOpen() throws IOException {
    if (closed) {
      throw new IOException("Opaque graph command session is retired");
    }
  }

  public synchronized Snapshot snapshot() {
    return new Snapshot(
        epoch,
        limits,
        budget.snapshot().limitBytes(),
        representatives.size(),
        identities.size(),
        values.size(),
        versions.size(),
        closed ? 0 : control.bytes(),
        representatives.pinBytes * representatives.size()
            + identities.pinBytes * identities.size()
            + values.pinBytes * values.size()
            + versions.pinBytes * versions.size(),
        rejections,
        closed);
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    representatives.clear();
    identities.clear();
    values.clear();
    versions.clear();
    control.close();
  }

  private record Slot<T>(T value, int index, UUID nonce, ByteBudget.Lease pin) {}

  private static final class Table<T> {
    final int kind;
    final int maximum;
    final long pinBytes;
    Map<T, Slot<T>> index;
    ArrayList<Slot<T>> slots;

    Table(int kind, int maximum, long pinBytes, boolean identity) {
      this.kind = kind;
      this.maximum = maximum;
      this.pinBytes = pinBytes;
      index = identity ? new IdentityHashMap<>(maximum) : new HashMap<>(maximum * 2);
      slots = new ArrayList<>(maximum);
    }

    int size() {
      return slots == null ? 0 : slots.size();
    }

    void clear() {
      // Remove native aliases before their declared pin allowance becomes reusable. The helper
      // frame drops its Slot before close() can notify budget waiters.
      index = null;
      for (int i = 0; i < slots.size(); i++) {
        removePin(i).close();
      }
      // Drop backing arrays too before returning their control allowance.
      slots = null;
    }

    private ByteBudget.Lease removePin(int index) {
      return slots.set(index, null).pin;
    }
  }
}
