// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.analysis.config.FragmentOptions;
import com.google.devtools.build.lib.skyframe.ActionExecutionValue;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.ActionNamespace;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.ActionPublicationOwner;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Descriptor;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.Published;
import com.google.devtools.build.lib.skywalker.NativeRunfilesIdentityAdapter.RestoreAttempt;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.Digest;
import com.google.devtools.build.lib.vfs.FileSystem;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.annotation.Nullable;

/** Finite action-publication ownership. Tickets contain no native values or encoded arrays. */
final class ActionRunfilesPaging implements AutoCloseable {
  static final int MAX_RECORD_BYTES = 4 << 20;
  private final RunfilesAdmissionProfile profile;
  private final UUID epoch;
  private final ByteBudget.Lease retainedReservation;
  private final ByteBudget retained;
  private final NativeRunfilesIdentityAdapter authority;
  private final String codecIdentity;
  private final Set<Ticket> tickets = new HashSet<>();
  private int peakTickets;
  private boolean closing;
  private boolean closed;
  @Nullable private IOException unreportedCleanupFailure;

  ActionRunfilesPaging(
      FileSystem fs,
      Iterable<Class<? extends FragmentOptions>> optionClasses,
      String runtimeIdentity,
      UUID epoch,
      ByteBudget root,
      RunfilesAdmissionProfile profile)
      throws IOException {
    this.profile = java.util.Objects.requireNonNull(profile);
    if (root.snapshot().limitBytes() < profile.minimumRootBytes()) {
      throw new IOException(
          "Finite runfiles paging requires at least "
              + profile.minimumRootBytes()
              + " explicitly configured accounted working-set bytes");
    }
    this.epoch = epoch;
    var reservation = root.tryAcquire(profile.retainedBytes());
    if (reservation == null) {
      throw new IOException("Finite runfiles identity authority capacity is unavailable");
    }
    retainedReservation = reservation;
    try {
      retained = reservation.subBudget(profile.retainedBytes());
      // Strict options require a SHA-256 identity. This authority admits only the current process;
      // the pager epoch prevents reopening these bytes under another implementation/runtime.
      String runtimeSchemaIdentity =
          SqliteCompletionStore.digest(
                  ("action-runfiles-owned-runtime-v2\n"
                          + runtimeIdentity
                          + "\n"
                          + epoch
                          + "\n"
                          + profile.digest())
                      .getBytes(StandardCharsets.UTF_8),
                  List.of())
              .hex();
      var codec =
          new NativeRunfilesValueCodec(
              fs,
              optionClasses,
              runtimeSchemaIdentity,
              profile.serializationLimits(),
              MAX_RECORD_BYTES,
              profile);
      codecIdentity = "action-runfiles-owned-v2:" + codec.formatId();
      authority =
          new NativeRunfilesIdentityAdapter(
              codec,
              new ActionNamespace(epoch, UUID.randomUUID()),
              retained,
              profile.maximumLivePartitions(),
              profile.maximumPages(),
              MAX_RECORD_BYTES,
              profile);
    } catch (IOException | RuntimeException | Error failure) {
      try {
        reservation.close();
      } catch (RuntimeException | Error cleanupFailure) {
        if (cleanupFailure != failure) {
          failure.addSuppressed(cleanupFailure);
        }
      }
      throw failure;
    }
  }

  String codecIdentity() {
    return codecIdentity;
  }

  RunfilesAdmissionProfile profile() {
    return profile;
  }

  long workspaceBytes() {
    return authority.operationBytes();
  }

  NativeRunfilesIdentityAdapter.Snapshot snapshot() {
    return authority.snapshot();
  }

  NativeRunfilesIdentityAdapter.Measurement measurement() {
    return authority.measurement();
  }

  List<NativeRunfilesIdentityAdapter.PageCoverage> pageCoverage() {
    return authority.pageCoverage();
  }

  synchronized SkyWalkerActionValuePager.RunfilesTicketSnapshot ticketSnapshot() {
    return new SkyWalkerActionValuePager.RunfilesTicketSnapshot(tickets.size(), peakTickets);
  }

  Ticket admit(long generation) throws IOException {
    ByteBudget.Lease charge = null;
    Ticket ticket = null;
    try {
      synchronized (this) {
        if (closing || tickets.size() >= profile.maximumTickets()) {
          throw new IOException(
              "Finite runfiles publication ticket capacity exhausted or retiring");
        }
        charge = retained.tryAcquire(1024);
        if (charge == null) {
          throw new IOException("Finite runfiles ticket byte capacity exhausted");
        }
        ticket = new Ticket(generation, charge);
        tickets.add(ticket);
        peakTickets = Math.max(peakTickets, tickets.size());
        return ticket;
      }
    } catch (IOException | RuntimeException | Error failure) {
      synchronized (this) {
        if (ticket != null) {
          tickets.remove(ticket);
        }
      }
      if (charge != null) {
        try {
          charge.close();
        } catch (RuntimeException | Error cleanupFailure) {
          if (cleanupFailure != failure) {
            failure.addSuppressed(cleanupFailure);
          }
        }
      }
      throw failure;
    }
  }

  final class Ticket implements AutoCloseable {
    private final long generation;
    private final ByteBudget.Lease charge;
    @Nullable private Descriptor descriptor;
    @Nullable private ActionPublicationOwner owner;
    @Nullable private RestoreAttempt restoreAttempt;
    private int operations;
    private boolean publicationStarted;
    private boolean retired;
    private boolean cleaning;
    private boolean released;
    @Nullable private IOException cleanupFailure;

    Ticket(long generation, ByteBudget.Lease charge) {
      this.generation = generation;
      this.charge = charge;
    }

    Published publish(
        Digest keyBinding,
        ActionLookupData key,
        ActionExecutionValue original,
        ByteBudget workspace)
        throws IOException {
      synchronized (this) {
        checkOpen();
        if (publicationStarted) {
          throw new IOException("Runfiles ticket was already published");
        }
        publicationStarted = true;
        owner = new ActionPublicationOwner(epoch, generation, keyBinding);
        operations++;
      }
      try {
        var published = authority.publish(owner, key, original, workspace);
        synchronized (this) {
          descriptor = published.descriptor();
          checkOpen();
        }
        return published;
      } finally {
        finished();
      }
    }

    ActionExecutionValue restore(ActionLookupData key, byte[] bytes, ByteBudget workspace)
        throws IOException {
      Descriptor expected;
      ActionPublicationOwner binding;
      synchronized (this) {
        checkOpen();
        expected = java.util.Objects.requireNonNull(descriptor);
        binding = java.util.Objects.requireNonNull(owner);
        operations++;
      }
      try (var attempt = authority.newAttempt()) {
        boolean cancel;
        synchronized (this) {
          restoreAttempt = attempt;
          cancel = retired;
        }
        if (cancel) {
          attempt.cancel();
        }
        return authority.restore(binding, key, expected, bytes, attempt, workspace);
      } finally {
        synchronized (this) {
          restoreAttempt = null;
        }
        finished();
      }
    }

    synchronized Descriptor descriptor() throws IOException {
      checkOpen();
      if (descriptor == null) {
        throw new IOException("Runfiles page is not published");
      }
      return descriptor;
    }

    private void checkOpen() throws IOException {
      if (retired) {
        throw new IOException("Runfiles publication generation is retired");
      }
    }

    private void finished() {
      synchronized (this) {
        operations--;
      }
      cleanup();
    }

    @Override
    public void close() {
      RestoreAttempt cancel;
      synchronized (this) {
        retired = true;
        cancel = restoreAttempt;
      }
      if (cancel != null) {
        cancel.cancel();
      }
      cleanup();
    }

    private void cleanup() {
      Descriptor page;
      synchronized (this) {
        if (!retired || operations != 0 || cleaning || released) {
          return;
        }
        cleaning = true;
        page = descriptor;
      }
      try {
        if (page != null) {
          authority.retire(page);
          synchronized (this) {
            descriptor = null;
          }
        }
        charge.close();
        synchronized (this) {
          released = true;
        }
        synchronized (ActionRunfilesPaging.this) {
          tickets.remove(this);
        }
      } catch (IOException | RuntimeException failure) {
        IOException reported =
            failure instanceof IOException io
                ? io
                : new IOException("Runfiles page cleanup failed", failure);
        synchronized (this) {
          cleanupFailure = reported;
        }
        synchronized (ActionRunfilesPaging.this) {
          if (unreportedCleanupFailure == null) {
            unreportedCleanupFailure = reported;
          }
        }
      } finally {
        synchronized (this) {
          cleaning = false;
        }
      }
    }
  }

  /** Called after graph retirement and executor drain; unfinished cleanup remains owned. */
  @Override
  public void close() throws IOException {
    List<Ticket> pending;
    synchronized (this) {
      if (closed) {
        if (unreportedCleanupFailure != null) {
          IOException failure = unreportedCleanupFailure;
          unreportedCleanupFailure = null;
          throw failure;
        }
        return;
      }
      closing = true;
      pending = List.copyOf(tickets);
    }
    pending.forEach(Ticket::close);
    synchronized (this) {
      if (!tickets.isEmpty()) {
        IOException failure = new IOException("Runfiles publication ownership is still retiring");
        for (Ticket ticket : tickets) {
          synchronized (ticket) {
            if (ticket.cleanupFailure != null) {
              failure.addSuppressed(ticket.cleanupFailure);
            }
          }
        }
        unreportedCleanupFailure = null; // This close reports the still-owned cleanup failure.
        throw failure;
      }
    }
    authority.close();
    retainedReservation.close();
    synchronized (this) {
      closed = true;
      if (unreportedCleanupFailure != null) {
        IOException failure = unreportedCleanupFailure;
        unreportedCleanupFailure = null;
        throw failure;
      }
    }
  }
}
