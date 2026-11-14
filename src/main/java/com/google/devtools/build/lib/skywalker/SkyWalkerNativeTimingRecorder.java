// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.ActionExecutionMetadata;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.DerivedArtifact;
import com.google.devtools.build.lib.actions.NativeExecutionTrace;
import com.google.devtools.build.lib.actions.Spawn;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.skyframe.ConfiguredTargetKey;
import com.google.devtools.build.lib.skyframe.WorkspaceStatusValue;
import com.google.devtools.build.skyframe.SkyKey;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import javax.annotation.Nullable;

/**
 * Bounded command-local evidence, not a scheduler or a retained action index.
 *
 * <p>Every enabled request is recorded, including repeats. Offline consumers derive first demand.
 * Java nanoTime timestamps share only this JVM's monotonic clock domain; external clock alignment
 * requires separate qualification. Helper-launch records do not identify payload exec or workers.
 * The owning module publishes the final file only after successful drain AND stream close.
 */
public final class SkyWalkerNativeTimingRecorder implements NativeExecutionTrace, AutoCloseable {
  static final int MAGIC = 0x53574e54;
  static final int VERSION = 1;
  static final int FOOTER = -1;
  static final int DEFAULT_SLOTS = 64;
  static final int DEFAULT_SLOT_BYTES = 16384;
  static final int WRITER_BUFFER_BYTES = 16384;
  private final OutputStream output;
  private final String invocation;
  private final long observationStartNanos = System.nanoTime();
  private final ArrayBlockingQueue<Slot> free;
  private final ArrayBlockingQueue<Slot> ready;
  private final Thread writer;
  private final AtomicReference<IOException> failure = new AtomicReference<>();
  private boolean started;
  private boolean startFailed;
  private boolean closing;
  private int producers;
  private volatile boolean writerFinished;
  private boolean outputClosed;
  private boolean outputCloseInProgress;
  private long written;

  public SkyWalkerNativeTimingRecorder(OutputStream output, String invocation) {
    this(output, invocation, DEFAULT_SLOTS, DEFAULT_SLOT_BYTES);
  }

  SkyWalkerNativeTimingRecorder(OutputStream output, String invocation, int slots, int slotBytes) {
    if (slots < 1
        || slots > 1024
        || slotBytes < 128
        || slotBytes > 65536
        || invocation.length() > 128) {
      throw new IllegalArgumentException("Invalid bounded native trace configuration");
    }
    this.output = output;
    this.invocation = invocation;
    free = new ArrayBlockingQueue<>(slots);
    ready = new ArrayBlockingQueue<>(slots);
    for (int i = 0; i < slots; i++) {
      free.add(new Slot(slotBytes));
    }
    writer = Thread.ofPlatform().daemon(true).name("skywalker-native-trace").unstarted(this::write);
  }

  /** Separate from construction so the module owns the recorder before asynchronous I/O starts. */
  public synchronized void start() {
    if (started || closing) {
      throw new IllegalStateException("Native trace has already started or is closing");
    }
    startWriter();
  }

  private void startWriter() {
    try {
      writer.start();
      started = true;
    } catch (RuntimeException | Error error) {
      startFailed = true;
      closing = true;
      fail(new IOException("Native trace writer could not start", error));
      throw error;
    }
  }

  @Override
  public void requested(@Nullable SkyKey parent, SkyKey child, boolean registration) {
    if (child instanceof ActionLookupData action) {
      record(
          registration
              ? Event.DEPENDENCY_REGISTRATION
              : parent == null ? Event.ROOT_DEMAND : Event.DEPENDENCY_DEMAND,
          action,
          null,
          -1,
          "");
    }
  }

  @Override
  public void action(Event event, ActionLookupData key) {
    record(event, key, null, -1, "");
  }

  @Override
  public void action(Event event, ActionExecutionMetadata action) {
    ActionLookupData key = outputOwner(action);
    if (key != null) {
      record(event, key, null, -1, "");
    }
  }

  @Override
  public void binding(ActionLookupData requested, ActionExecutionMetadata action) {
    ActionLookupData outputOwner = outputOwner(action);
    if (outputOwner != null) {
      record(Event.ACTION_BINDING, requested, outputOwner, -1, "");
    }
  }

  @Override
  public void executionOwner(ActionLookupData requested, ActionLookupData selectedOwner) {
    record(Event.EXECUTION_OWNER_SELECTION, requested, selectedOwner, -1, "");
  }

  @Override
  public void spawn(Event event, Spawn spawn, int spawnId, String runner) {
    if (!runner.equals("linux-sandbox")) {
      fail(new IOException("Native trace cohort supports only the linux-sandbox runner"));
      return;
    }
    ActionLookupData key = outputOwner(spawn.getResourceOwner());
    if (key != null) {
      record(event, key, null, spawnId, runner);
    }
  }

  @Nullable
  private ActionLookupData outputOwner(ActionExecutionMetadata action) {
    if (!(action.getPrimaryOutput() instanceof DerivedArtifact output)
        || !output.hasKnownGeneratingAction()) {
      fail(new IOException("Native trace action has no exact generating action identity"));
      return null;
    }
    return output.getGeneratingActionKey();
  }

  private void record(
      Event event,
      ActionLookupData key,
      @Nullable ActionLookupData related,
      int spawnId,
      String runner) {
    long nanos = System.nanoTime();
    synchronized (this) {
      if (closing) {
        fail(new IOException("Native trace received an event after command observation closed"));
        return;
      }
      if (failure.get() != null) {
        return;
      }
      producers++;
    }
    Slot slot = null;
    try {
      slot = free.poll();
      if (slot == null) {
        fail(new IOException("Native trace buffer exhausted; evidence is incomplete"));
        return;
      }
      slot.size = 0;
      var out = slot.data;
      out.writeByte(event.ordinal());
      out.writeLong(nanos);
      out.writeLong(Thread.currentThread().threadId());
      out.writeInt(spawnId);
      slot.text(runner);
      identity(slot, key);
      out.writeBoolean(related != null);
      if (related != null) {
        identity(slot, related);
      }
      // Admission owns one fixed slot throughout encoding and write; no graph object enters queue.
      ready.add(slot);
      slot = null;
    } catch (IOException | RuntimeException error) {
      fail(
          error instanceof IOException io
              ? io
              : new IOException("Invalid native trace record", error));
    } catch (Error error) {
      fail(new IOException("Native trace producer failed", error));
      throw error;
    } finally {
      if (slot != null) {
        free.add(slot);
      }
      synchronized (this) {
        producers--;
      }
      LockSupport.unpark(writer);
    }
  }

  private static void identity(Slot slot, ActionLookupData key) throws IOException {
    var out = slot.data;
    var owner = key.getActionLookupKey();
    if (owner instanceof ConfiguredTargetKey target) {
      out.writeByte(1);
      label(slot, target.getLabel());
      var configuration = target.getConfigurationKey();
      out.writeBoolean(configuration != null);
      if (configuration != null) {
        slot.text(configuration.getOptions().checksum());
      }
      out.writeBoolean(target.getExecutionPlatformLabel() != null);
      if (target.getExecutionPlatformLabel() != null) {
        label(slot, target.getExecutionPlatformLabel());
      }
      out.writeBoolean(target.shouldApplyRuleTransition());
    } else if (owner == WorkspaceStatusValue.BUILD_INFO_KEY) {
      out.writeByte(2);
    } else {
      throw new IOException("Unsupported native trace action-owner type");
    }
    out.writeInt(key.getActionIndex());
    out.writeBoolean(key.valueIsShareable());
  }

  private static void label(Slot slot, Label label) throws IOException {
    if (!label.getRepository().isVisible()) {
      throw new IOException("Native trace cannot encode a non-visible repository identity");
    }
    slot.text(label.getRepository().getName());
    slot.text(label.getPackageName());
    slot.text(label.getName());
  }

  private void fail(IOException error) {
    failure.compareAndSet(null, error);
  }

  private synchronized boolean drainComplete() {
    return closing && producers == 0 && ready.isEmpty();
  }

  private void write() {
    // One additional fixed buffer avoids one system call per scalar field. It is part of the
    // recorder's declared storage, independently of the bounded producer slots.
    var out = new DataOutputStream(new BufferedOutputStream(output, WRITER_BUFFER_BYTES));
    boolean writable = true;
    try {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeUTF(invocation);
      out.writeUTF("java.lang.System.nanoTime:JVM-local");
      out.writeLong(observationStartNanos);
      while (true) {
        Slot slot = ready.poll();
        if (slot == null) {
          if (drainComplete()) {
            break;
          }
          LockSupport.park(this);
          continue;
        }
        try {
          if (writable) {
            out.writeInt(slot.size);
            out.write(slot.bytes, 0, slot.size);
            written++;
          }
        } catch (IOException error) {
          writable = false;
          fail(error);
        } finally {
          free.add(slot);
        }
      }
      if (writable) {
        out.writeInt(FOOTER);
        out.writeBoolean(failure.get() == null);
        out.writeLong(written);
        out.writeLong(System.nanoTime());
        out.flush();
      }
    } catch (IOException | RuntimeException error) {
      fail(
          error instanceof IOException io
              ? io
              : new IOException("Native trace writer failed", error));
    } catch (Error error) {
      fail(new IOException("Native trace writer failed", error));
      throw error;
    } finally {
      // Header failure must also return every admitted slot before the writer can retire.
      while (!drainComplete()) {
        Slot slot = ready.poll();
        if (slot != null) {
          free.add(slot);
        } else {
          LockSupport.park(this);
        }
      }
      try {
        closeOutput();
      } catch (IOException error) {
        fail(error);
      } finally {
        writerFinished = true;
      }
    }
  }

  /** A failed drain keeps this owner live; the module must retry before admitting another trace. */
  @Override
  public void close() throws IOException {
    synchronized (this) {
      if (!started && !startFailed) {
        startWriter();
      }
      closing = true;
      if (startFailed) {
        if (producers != 0) {
          throw new IOException(
              "Native trace producer is still retiring after writer-start failure");
        }
        Slot slot;
        while ((slot = ready.poll()) != null) {
          free.add(slot);
        }
        writerFinished = true;
      }
    }
    LockSupport.unpark(writer);
    try {
      writer.join(30000);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      IOException error = new IOException("Interrupted while draining native trace", interrupted);
      fail(error);
      throw error;
    }
    if (!writerFinished) {
      IOException error = new IOException("Native trace drain did not finish; owner retained");
      fail(error);
      throw error;
    }
    // An OutputStream.close exception does not prove that its resource was released. Retry outside
    // the recorder monitor, retaining ownership until one close attempt succeeds.
    closeOutput();
    IOException error = failure.get();
    if (error != null) {
      throw error;
    }
  }

  public synchronized boolean isTerminal() {
    return writerFinished && outputClosed;
  }

  private void closeOutput() throws IOException {
    synchronized (this) {
      if (outputClosed) {
        return;
      }
      if (outputCloseInProgress) {
        throw new IOException("Native trace output close is still in progress; owner retained");
      }
      outputCloseInProgress = true;
    }
    try {
      output.close();
      synchronized (this) {
        outputClosed = true;
      }
    } catch (IOException | RuntimeException error) {
      IOException io =
          error instanceof IOException value
              ? value
              : new IOException("Native trace output close failed", error);
      fail(io);
      throw io;
    } catch (Error error) {
      fail(new IOException("Native trace output close failed", error));
      throw error;
    } finally {
      synchronized (this) {
        outputCloseInProgress = false;
      }
    }
  }

  /** Fixed storage owned from admission until the writer returns this slot. */
  private static final class Slot extends OutputStream {
    final byte[] bytes;
    final DataOutputStream data = new DataOutputStream(this);
    int size;

    Slot(int capacity) {
      bytes = new byte[capacity];
    }

    @Override
    public void write(int value) throws IOException {
      if (size == bytes.length) {
        throw new IOException("Native trace record exceeds fixed slot");
      }
      bytes[size++] = (byte) value;
    }

    void text(String text) throws IOException {
      int count = 0;
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        if (Character.isHighSurrogate(c)) {
          if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) {
            throw new IOException("Malformed trace identity text");
          }
          count += 4;
        } else if (Character.isLowSurrogate(c)) {
          throw new IOException("Malformed trace identity text");
        } else {
          count += c < 128 ? 1 : c < 2048 ? 2 : 3;
        }
        if (count > bytes.length - size - 4) {
          throw new IOException("Native trace identity exceeds fixed slot");
        }
      }
      data.writeInt(count);
      for (int i = 0; i < text.length(); i++) {
        int c = text.charAt(i);
        if (Character.isHighSurrogate((char) c)) {
          c = Character.toCodePoint((char) c, text.charAt(++i));
        }
        if (c < 128) {
          write(c);
        } else if (c < 2048) {
          write(0xc0 | c >> 6);
          write(0x80 | c & 63);
        } else if (c < 65536) {
          write(0xe0 | c >> 12);
          write(0x80 | c >> 6 & 63);
          write(0x80 | c & 63);
        } else {
          write(0xf0 | c >> 18);
          write(0x80 | c >> 12 & 63);
          write(0x80 | c >> 6 & 63);
          write(0x80 | c & 63);
        }
      }
    }
  }
}
