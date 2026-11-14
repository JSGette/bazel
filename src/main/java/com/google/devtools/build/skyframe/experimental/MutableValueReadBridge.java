// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.skyframe;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.skywalker.ByteBudget;
import com.google.devtools.build.lib.skywalker.MutableGenerationRegistry;
import com.google.devtools.build.lib.skywalker.SqliteCompletionStore.MutableGeneration;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import javax.annotation.Nullable;

/**
 * Independently owned Skyframe reads over a shared exact mutable-generation authority.
 *
 * <p>Descriptors do not acquire a value, pin or cell. Opening a read scope admits bounded
 * structural ownership before its asynchronous dispatcher acquires a registry Scope. Issued decoded
 * leases keep that Scope alive through their last use. Closing a read scope fences new leases but
 * preserves existing ones; failed cleanup remains in the bounded restoration registry for explicit
 * retry.
 *
 * <p>The independent read pin is a registry Scope, retired before its close future completes. The
 * authority separately owns the shared cell's physical store pin, canonical payload and outstanding
 * I/O debt. Callers must drain/close that authority after retiring this bridge, including reporting
 * its sticky I/O failures. Closing this bridge does not close a shared authority or prove total
 * heap reclamation. Descriptors belong to the graph's own admission domain.
 *
 * <p>This bridges reads of already persisted generations. It does not establish semantic validity,
 * register producer publication, or enable any production graph/pager factory. The caller must bind
 * each descriptor to the authoritative native graph's exact generation and lifetime.
 */
public final class MutableValueReadBridge<V extends SkyValue> {
  private final MutableGenerationRegistry<V> generations;
  private final ExternalValueRestorationRegistry reads;
  // At most one continuation per admitted read. The trampoline avoids recursive future chains
  // when another reader races admission and immediately retires the same generation again.
  private final Executor admissionContinuations =
      MoreExecutors.newSequentialExecutor(MoreExecutors.directExecutor());
  private volatile boolean closing;

  public MutableValueReadBridge(MutableGenerationRegistry<V> generations, ByteBudget readBudget) {
    this.generations = Objects.requireNonNull(generations);
    Objects.requireNonNull(readBudget);
    reads =
        new ExternalValueRestorationRegistry(
            bytes -> {
              ByteBudget.Lease charge = readBudget.tryAcquire(bytes);
              if (charge == null) {
                throw new DiskBackedProcessableGraph.CapacityException(
                    "Mutable read ownership capacity exhausted");
              }
              return charge::close;
            },
            value -> {
              ((OwnedRead) value).closePin();
              return Futures.immediateVoidFuture();
            });
  }

  /** Creates a caller-owned immutable descriptor without performing or scheduling store I/O. */
  public SkyValueReference reference(MutableGeneration identity, long declaredResidentBytes) {
    Objects.requireNonNull(identity);
    if (declaredResidentBytes <= 0) {
      throw new IllegalArgumentException("Mutable read resident bound must be positive");
    }
    if (closing) {
      throw new IllegalStateException("Mutable read bridge is retiring");
    }
    return new Reference(identity, declaredResidentBytes);
  }

  /**
   * Creates an initially cold descriptor whose producer still owns publication. The supplied
   * readiness must succeed only after durable materialized admission and native binding. It carries
   * identity, never a decoded payload. Each reader admits its bounded owner before waiting; closing
   * a reader cannot cancel the producer, and a late acquisition remains owned until retired.
   */
  public SkyValueReference referenceWhenPublished(
      ListenableFuture<MutableGeneration> published,
      long declaredResidentBytes,
      int maximumIdentityCharacters) {
    Objects.requireNonNull(published);
    if (declaredResidentBytes <= 0
        || maximumIdentityCharacters < 1
        || maximumIdentityCharacters > 65536) {
      throw new IllegalArgumentException("Invalid deferred mutable read bounds");
    }
    if (closing) {
      throw new IllegalStateException("Mutable read bridge is retiring");
    }
    return new SkyValueReference() {
      @Override
      public boolean usesReadScopes() {
        return true;
      }

      @Override
      public Residency residencyForDiagnostics() {
        return closing ? Residency.UNAVAILABLE : Residency.UNKNOWN;
      }

      @Override
      public ReadScope openReadScope() {
        var owner = reads.admit(1024L + 2L * maximumIdentityCharacters);
        var scope = new OwnedReadScope(owner);
        try {
          var unused =
              owner.start(
                  () -> {
                    var result = SettableFuture.<SkyValueReference>create();
                    published.addListener(
                        () -> {
                          try {
                            MutableGeneration identity =
                                Objects.requireNonNull(Futures.getDone(published));
                            var key = identity.candidate().key();
                            long characters =
                                key.semanticKey().length()
                                    + (long) key.snapshot().length()
                                    + key.codec().length();
                            if (characters > maximumIdentityCharacters) {
                              throw new IOException(
                                  "Published mutable identity exceeds its declared bound");
                            }
                            result.setFuture(
                                new ReadAcquisition(identity, declaredResidentBytes).start());
                          } catch (ExecutionException failure) {
                            result.setException(failure.getCause());
                          } catch (IOException | RuntimeException | Error failure) {
                            result.setException(failure);
                          }
                        },
                        admissionContinuations);
                    return result;
                  });
        } catch (RuntimeException | Error failure) {
          owner.schedulingFailed(failure);
          var unused = owner.closeAsync();
          throw failure;
        }
        return scope;
      }

      @Override
      public Lease acquireResident() {
        throw new IllegalStateException("Mutable values require an independent read scope");
      }

      @Override
      public ListenableFuture<Void> requestResident() {
        throw new IllegalStateException("Mutable values require an independent read scope");
      }

      @Override
      public SkyValue readBlocking() {
        throw new IllegalStateException(
            "Mutable values require acquireBlocking and an owned lease");
      }

      @Override
      public void graphPublished(SkyKey key, Version version) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(version);
      }
    };
  }

  /** Retries retained read cleanup only; generation I/O repair belongs to the shared authority. */
  public void retry() {
    reads.retry();
  }

  /** Read cleanup fence; the separate authority fence owns shared cell I/O and physical pins. */
  public ListenableFuture<Void> whenIdle() {
    return reads.whenIdle();
  }

  /** Closes all read scopes, waiting asynchronously for already issued leases and cleanup. */
  public ListenableFuture<Void> closeAsync() {
    closing = true;
    reads.beginClose();
    return reads.whenIdle();
  }

  public int activeReadsForTesting() {
    return reads.ownerCountForTesting();
  }

  private final class Reference implements SkyValueReference {
    private final MutableGeneration identity;
    private final long declaredResidentBytes;

    Reference(MutableGeneration identity, long declaredResidentBytes) {
      this.identity = identity;
      this.declaredResidentBytes = declaredResidentBytes;
    }

    @Override
    public boolean usesReadScopes() {
      return true;
    }

    @Override
    public Residency residencyForDiagnostics() {
      if (closing) {
        return Residency.UNAVAILABLE;
      }
      return switch (generations.residency(identity)) {
        case RESIDENT -> Residency.RESIDENT;
        case NONRESIDENT -> Residency.NONRESIDENT;
        case UNAVAILABLE -> Residency.UNAVAILABLE;
      };
    }

    @Override
    public ReadScope openReadScope() {
      var key = identity.candidate().key();
      long bytes =
          1024L
              + 2L
                  * (key.semanticKey().length()
                      + (long) key.snapshot().length()
                      + key.codec().length());
      var owner = reads.admit(bytes);
      var result = new OwnedReadScope(owner);
      try {
        // ReadScope.requestResident observes acquisition failures; the scope owns retirement.
        var unused =
            owner.start(() -> new ReadAcquisition(identity, declaredResidentBytes).start());
      } catch (RuntimeException | Error failure) {
        owner.schedulingFailed(failure);
        var unused = owner.closeAsync();
        throw failure;
      }
      return result;
    }

    @Override
    public Lease acquireResident() {
      throw new IllegalStateException("Mutable values require an independent read scope");
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      throw new IllegalStateException("Mutable values require an independent read scope");
    }

    @Override
    public SkyValue readBlocking() {
      // The legacy inspection API releases ownership before returning its raw value. A guarded
      // mutable wrapper and any providers reachable through it need an owned lease instead.
      throw new IllegalStateException("Mutable values require acquireBlocking and an owned lease");
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      Objects.requireNonNull(key);
      Objects.requireNonNull(version);
      // The caller's authoritative graph binds the descriptor. Acknowledgement is not a new
      // completion certificate and must not allocate, acquire, or refresh a generation.
    }
  }

  private static final class OwnedReadScope implements SkyValueReference.ReadScope {
    private final ExternalValueRestorationRegistry.Owner owner;

    OwnedReadScope(ExternalValueRestorationRegistry.Owner owner) {
      this.owner = owner;
      owner.attach(this);
    }

    @Override
    public SkyValueReference.Lease acquireResident() {
      return owner.acquireResident();
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return owner.requestResident();
    }

    @Override
    public ListenableFuture<Void> closeAsync() {
      return owner.closeAsync();
    }
  }

  private interface OwnedRead extends SkyValueReference {
    void closePin();
  }

  /** One bounded state machine per owner, with no chain of retained retry futures. */
  private final class ReadAcquisition {
    private final MutableGeneration identity;
    private final long declaredResidentBytes;
    private final SettableFuture<SkyValueReference> result = SettableFuture.create();

    ReadAcquisition(MutableGeneration identity, long declaredResidentBytes) {
      this.identity = identity;
      this.declaredResidentBytes = declaredResidentBytes;
    }

    ListenableFuture<SkyValueReference> start() {
      attempt();
      return result;
    }

    private void attempt() {
      try {
        result.set(new ReadHandle(generations.admit(identity, declaredResidentBytes)));
      } catch (MutableGenerationRegistry.RetirementPendingException pending) {
        var ready = generations.whenRetirementAllowsAdmission(identity);
        ready.addListener(
            () -> {
              try {
                Futures.getDone(ready);
                attempt();
              } catch (ExecutionException failure) {
                result.setException(failure.getCause());
              } catch (RuntimeException | Error failure) {
                result.setException(failure);
              }
            },
            admissionContinuations);
      } catch (IOException | RuntimeException | Error failure) {
        result.setException(failure);
      }
    }
  }

  /** One admitted authority scope; its outer owner controls every issued lease's lifetime. */
  private final class ReadHandle implements OwnedRead {
    private final MutableGenerationRegistry<V>.Scope scope;

    ReadHandle(MutableGenerationRegistry<V>.Scope scope) {
      this.scope = scope;
    }

    @Override
    public void closePin() {
      scope.close();
    }

    @Override
    @Nullable
    public Lease acquireResident() {
      if (scope.valueIfReady() == null) {
        return null;
      }
      return new Lease() {
        private boolean closed;

        @Override
        public SkyValue value() {
          if (closed) {
            throw new IllegalStateException("Mutable value lease is closed");
          }
          return scope.value();
        }

        @Override
        public void close() {
          closed = true;
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      return scope.whenReady();
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      throw new UnsupportedOperationException("A borrowed read handle cannot be graph-published");
    }
  }
}
