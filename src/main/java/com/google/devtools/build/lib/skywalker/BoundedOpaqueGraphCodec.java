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
 * <p>This deliberately retains the original objects. Keys, versions and direct compatibility value
 * encodings remain command-owned; ordinary SQL value pins retire with their last committed row. It
 * serializes neither native closures nor contents, and cannot be reopened or adopted by another
 * codec instance. Pin weights and registry-control allowances are declared accounting units, not
 * measured transitive Java heap. There is no serialization fallback: an exhausted quota, wrong
 * handle, or reference value fails.
 */
public final class BoundedOpaqueGraphCodec
    implements DiskBackedProcessableGraph.Codec, AutoCloseable {
  public static final int HANDLE_BYTES = 44;
  private static final int MAGIC = 0x534f4731; // SOG1
  private static final long CONTROL_BYTES_PER_SLOT = 256;
  private static final long FIXED_CONTROL_BYTES = 4096;
  private static final long PREPARED_VALUE_BYTES = 256 + 2L * HANDLE_BYTES;
  private final UUID epoch = UUID.randomUUID();
  private final ByteBudget budget;
  private final Limits limits;
  private final ByteBudget.Lease control;
  private final Table<SkyKey> representatives;
  private final Table<SkyKey> identities;
  private final Table<SkyValue> values;
  private final Table<Version> versions;
  private boolean closed;
  private boolean closeRunning;
  private UUID graphRuntime;
  private ValueEncoding pendingValue;
  private ByteBudget.Lease pendingTicketReservation;
  private long ownedValueRecords;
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
      boolean closed,
      long ownedValueRecords,
      int pendingValueEncodings,
      long declaredTicketBytes) {}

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
    return "command-opaque-native-v2:" + epoch;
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
    checkValue(value);
    return encode(values, value, limit);
  }

  private void checkValue(SkyValue value) throws IOException {
    checkOpen();
    if (ValueWithMetadata.justValue(value) instanceof SkyValueReference) {
      throw new IOException("Opaque command graph does not transport SkyValueReference payloads");
    }
  }

  @Override
  public boolean ownsValueRecords() {
    return true;
  }

  @Override
  public synchronized DiskBackedProcessableGraph.Codec.PreparedValueEncoding prepareValue(
      SkyValue value, int limit, DiskBackedProcessableGraph.ValueRecordOwner owner)
      throws IOException {
    checkValue(value);
    if (value == null || limit < HANDLE_BYTES) {
      throw new IOException("Invalid or oversized opaque graph handle");
    }
    checkOwner(owner);
    if (pendingTicketReservation != null) {
      throw new IOException("Opaque graph already owns an unsettled value encoding");
    }
    if (ownedValueRecords >= (long) limits.keyIdentities() + 1) {
      throw new IOException("Opaque graph value ownership exceeds its finite row bound");
    }
    // Reserve both bounded handle copies and ticket control before admitting the native pin.
    ByteBudget.Lease ticket = budget.tryAcquire(PREPARED_VALUE_BYTES);
    if (ticket == null) {
      rejections++;
      throw new IOException("Opaque graph value ticket exceeds its working-set budget");
    }
    pendingTicketReservation = ticket;
    // Install the one cleanup owner before admission can fail. A failed preparation is terminal
    // for this graph; no refund listener runs under its SQL/codec monitor.
    pendingValue = new ValueEncoding(null, new byte[0], ticket);
    pendingValue.slot = admit(values, value, limit, pendingValue);
    pendingValue.bytes = handle(values, pendingValue.slot);
    return pendingValue;
  }

  private void checkOwner(DiskBackedProcessableGraph.ValueRecordOwner owner) throws IOException {
    if (graphRuntime == null) {
      graphRuntime = owner.graphRuntime();
    } else if (!graphRuntime.equals(owner.graphRuntime())) {
      throw new IOException("Opaque value owner belongs to another graph runtime");
    }
  }

  @Override
  public Runnable retireValue(DiskBackedProcessableGraph.ValueRecordOwner owner, byte[] bytes)
      throws IOException {
    ByteBudget.Lease refund;
    synchronized (this) {
      checkOpen();
      checkOwner(owner);
      Slot<SkyValue> slot = decodeSlot(values, bytes);
      if (slot.recordOwners == 0) {
        throw new IOException("Opaque value record has no committed owner");
      }
      // SQL serializes the trusted caller's exact generation retirement. Never use value equality
      // or retry this decrement after notification: only the authenticated slot is shared.
      slot.recordOwners--;
      ownedValueRecords--;
      refund = unpinUnownedValue(slot);
    }
    return refund == null ? () -> {} : refund::close;
  }

  private ByteBudget.Lease unpinUnownedValue(Slot<SkyValue> slot) {
    if (slot.commandPinned
        || slot.recordOwners != 0
        || (pendingValue != null && pendingValue.slot == slot)) {
      return null;
    }
    return values.remove(slot);
  }

  private final class ValueEncoding
      implements DiskBackedProcessableGraph.Codec.PreparedValueEncoding {
    private Slot<SkyValue> slot;
    private byte[] bytes;
    private ByteBudget.Lease ticket;
    private ByteBudget.Lease failedAdmissionPin;
    private boolean settled;

    ValueEncoding(Slot<SkyValue> slot, byte[] bytes, ByteBudget.Lease ticket) {
      this.slot = slot;
      this.bytes = bytes;
      this.ticket = ticket;
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public Runnable commit() {
      return finish(true);
    }

    @Override
    public Runnable discard() {
      return finish(false);
    }

    private Runnable finish(boolean commit) {
      ByteBudget.Lease ticketRefund;
      ByteBudget.Lease valueRefund;
      synchronized (BoundedOpaqueGraphCodec.this) {
        if (settled) {
          return () -> {};
        }
        if (pendingValue != this || (commit && (closed || slot == null))) {
          throw new IllegalStateException("Opaque value ticket lost its exact authority");
        }
        settled = true;
        pendingValue = null;
        pendingTicketReservation = null;
        if (commit) {
          slot.recordOwners++;
          ownedValueRecords++;
        }
        valueRefund = slot == null ? failedAdmissionPin : unpinUnownedValue(slot);
        failedAdmissionPin = null;
        slot = null;
        ticketRefund = ticket;
        ticket = null;
      }
      // No Slot/native object escapes in the callback. The graph invokes it outside its SQL lock.
      return () -> {
        try {
          if (valueRefund != null) {
            valueRefund.close();
          }
        } finally {
          ticketRefund.close();
        }
      };
    }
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
    Slot<T> slot = admit(table, value, limit);
    slot.commandPinned = true;
    return handle(table, slot);
  }

  private <T> Slot<T> admit(Table<T> table, T value, int limit) throws IOException {
    return admit(table, value, limit, null);
  }

  private <T> Slot<T> admit(Table<T> table, T value, int limit, ValueEncoding preparation)
      throws IOException {
    checkOpen();
    if (value == null || limit < HANDLE_BYTES) {
      throw new IOException("Invalid or oversized opaque graph handle");
    }
    Slot<T> slot = table.index.get(value);
    if (slot == null) {
      if (table.size() >= table.maximum) {
        rejections++;
        throw new IOException("Opaque graph registry count limit reached for kind " + table.kind);
      }
      ByteBudget.Lease pin = budget.tryAcquire(table.pinBytes);
      if (pin == null) {
        rejections++;
        throw new IOException("Opaque graph declared native pins exceed the working-set budget");
      }
      if (preparation != null) {
        // Own the reservation before UUID/Slot allocation can fail, not merely before insertion.
        preparation.failedAdmissionPin = pin;
      }
      int index = table.freeCount == 0 ? table.slots.size() : table.free[table.freeCount - 1];
      slot = new Slot<>(value, index, UUID.randomUUID(), pin);
      try {
        table.index.put(value, slot);
        if (table.freeCount == 0) {
          table.slots.add(slot);
        } else {
          table.slots.set(index, slot);
          table.freeCount--;
        }
        table.live++;
        if (preparation != null) {
          preparation.failedAdmissionPin = null;
        }
      } catch (RuntimeException | Error failure) {
        table.index.remove(value);
        if (preparation == null) {
          pin.close();
        } else {
          preparation.failedAdmissionPin = pin;
        }
        throw failure;
      }
    }
    return slot;
  }

  private <T> byte[] handle(Table<T> table, Slot<T> slot) {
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
    return decodeSlot(table, bytes).value;
  }

  private <T> Slot<T> decodeSlot(Table<T> table, byte[] bytes) throws IOException {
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
    if (slot == null
        || in.getLong() != slot.nonce.getMostSignificantBits()
        || in.getLong() != slot.nonce.getLeastSignificantBits()) {
      throw new IOException("Opaque graph handle does not match its admitted native identity");
    }
    return slot;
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
            + versions.pinBytes * versions.size()
            + (pendingValue == null || pendingValue.failedAdmissionPin == null
                ? 0
                : pendingValue.failedAdmissionPin.bytes()),
        rejections,
        closed,
        ownedValueRecords,
        pendingTicketReservation == null ? 0 : 1,
        pendingTicketReservation == null ? 0 : pendingTicketReservation.bytes());
  }

  @Override
  public void close() {
    Runnable pendingRefund;
    synchronized (this) {
      if (closeRunning) {
        throw new IllegalStateException("Opaque registry retirement is already running");
      }
      if (closed && representatives.slots == null) {
        return;
      }
      closeRunning = true;
      closed = true;
      if (pendingValue != null) {
        pendingRefund = pendingValue.discard();
      } else {
        ByteBudget.Lease reservation = pendingTicketReservation;
        pendingTicketReservation = null;
        pendingRefund = reservation == null ? () -> {} : reservation::close;
      }
      representatives.index = null;
      identities.index = null;
      values.index = null;
      versions.index = null;
    }
    try {
      pendingRefund.run();
      for (Table<?> table : new Table<?>[] {representatives, identities, values, versions}) {
        int occupiedRange;
        synchronized (this) {
          occupiedRange = table.slots == null ? 0 : table.slots.size();
        }
        for (int i = 0; i < occupiedRange; i++) {
          ByteBudget.Lease pin;
          synchronized (this) {
            pin = table.removePin(i);
          }
          if (pin != null) {
            pin.close();
          }
        }
      }
      synchronized (this) {
        representatives.slots = null;
        identities.slots = null;
        values.slots = null;
        versions.slots = null;
        representatives.free = null;
        identities.free = null;
        values.free = null;
        versions.free = null;
        ownedValueRecords = 0;
      }
      control.close();
    } finally {
      synchronized (this) {
        closeRunning = false;
      }
    }
  }

  private static final class Slot<T> {
    final T value;
    final int index;
    final UUID nonce;
    final ByteBudget.Lease pin;
    boolean commandPinned;
    long recordOwners;

    Slot(T value, int index, UUID nonce, ByteBudget.Lease pin) {
      this.value = value;
      this.index = index;
      this.nonce = nonce;
      this.pin = pin;
    }
  }

  private static final class Table<T> {
    final int kind;
    final int maximum;
    final long pinBytes;
    Map<T, Slot<T>> index;
    ArrayList<Slot<T>> slots;
    int[] free;
    int freeCount;
    int live;

    Table(int kind, int maximum, long pinBytes, boolean identity) {
      this.kind = kind;
      this.maximum = maximum;
      this.pinBytes = pinBytes;
      index = identity ? new IdentityHashMap<>(maximum) : new HashMap<>(maximum * 2);
      slots = new ArrayList<>(maximum);
      // Fixed free-slot metadata is within the precharged table/control allowance.
      free = kind == 3 ? new int[maximum] : null;
    }

    int size() {
      return live;
    }

    ByteBudget.Lease remove(Slot<T> slot) {
      index.remove(slot.value);
      slots.set(slot.index, null);
      free[freeCount++] = slot.index;
      live--;
      return slot.pin;
    }

    private ByteBudget.Lease removePin(int index) {
      if (slots == null || index >= slots.size() || slots.get(index) == null) {
        return null;
      }
      live--;
      return slots.set(index, null).pin;
    }
  }
}
