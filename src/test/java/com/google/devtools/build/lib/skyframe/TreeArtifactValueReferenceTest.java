// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.ArtifactRoot;
import com.google.devtools.build.lib.actions.ArtifactRoot.RootType;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.Order;
import com.google.devtools.build.lib.testutil.Scratch;
import com.google.devtools.build.skyframe.IntVersion;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.SkyValueReference;
import com.google.devtools.build.skyframe.Version;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Projection ownership contracts; native codec and whole-payload GC are tested in integration. */
@RunWith(JUnit4.class)
public final class TreeArtifactValueReferenceTest {
  private static final ActionLookupData OWNER =
      ActionLookupData.create(ActionsTestUtil.NULL_ARTIFACT_OWNER, 0);
  private static final ArtifactRoot ROOT =
      ArtifactRoot.asDerivedRoot(new Scratch().resolve("/execroot"), RootType.OUTPUT, "out");

  @Test
  public void typedTreeLeasePinsParentAndClosesExactlyOnce() {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    var projection = new TreeArtifactValueReference(parent, tree);
    var lease = projection.acquireResident();
    assertThat(parent.readers).isEqualTo(1);
    assertThat(lease.value()).isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
    lease.close();
    lease.close();
    assertThat(parent.readers).isEqualTo(0);
    assertThat(parent.closes).isEqualTo(1);
    assertThrows(NullPointerException.class, lease::value);
  }

  @Test
  public void failedProjectedLeaseCloseRetainsTheExactParentForRetry() {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    var lease = new TreeArtifactValueReference(parent, tree).acquireResident();
    parent.failClose = true;
    assertThrows(IllegalStateException.class, lease::close);
    assertThat(parent.readers).isEqualTo(1);
    assertThat(lease.value()).isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
    parent.failClose = false;
    lease.close();
    lease.close();
    assertThat(parent.readers).isEqualTo(0);
    assertThat(parent.closes).isEqualTo(1);
  }

  @Test
  public void projectedReadScopeKeepsTypedLeaseAndParentRetirementFuture() throws Exception {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    var projection = new TreeArtifactValueReference(parent, tree);
    assertThat(projection.usesReadScopes()).isFalse();
    parent.scoped = true;
    assertThat(projection.usesReadScopes()).isTrue();
    var scope = projection.openReadScope();
    try (var lease = scope.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
      assertThat(parent.readers).isEqualTo(1);
    }
    var completion = scope.closeAsync();
    assertThat(parent.scopeCloses).isEqualTo(1);
    assertThat(completion.isDone()).isFalse();
    parent.scopeRetired.set(null);
    completion.get(1, TimeUnit.SECONDS);
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void treeAndActionReadinessShareParentHydrationWithoutCancellationPropagation()
      throws Exception {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    parent.resident = false;
    var projection = new TreeArtifactValueReference(parent, tree);
    assertThat(projection.acquireResident()).isNull();
    var treeReady = projection.requestResident();
    var actionReady = parent.requestResident();
    assertThat(parent.requests).isEqualTo(2);
    assertThat(parent.hydrations).isEqualTo(1);
    treeReady.cancel(false);
    assertThat(parent.ready.isCancelled()).isFalse();
    parent.restore();
    actionReady.get(1, TimeUnit.SECONDS);
    try (var lease = projection.acquireResident()) {
      assertThat(lease.value()).isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
    }
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void compatibilityReadUsesParentColdReadAccounting() {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    parent.resident = false;
    var projection = new TreeArtifactValueReference(parent, tree);
    assertThat(projection.readBlocking())
        .isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
    assertThat(parent.compatibilityReads).isEqualTo(1);
    assertThat(parent.coldCompatibilityReads).isEqualTo(1);
    assertThat(projection.readBlocking())
        .isSameInstanceAs(parent.payload.getTreeArtifactValue(tree));
    assertThat(parent.compatibilityReads).isEqualTo(2);
    assertThat(parent.coldCompatibilityReads).isEqualTo(1);
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void equalityRequiresSameParentGenerationAndArtifact() {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    var projection = new TreeArtifactValueReference(parent, tree);
    var same = new TreeArtifactValueReference(parent, tree("tree"));
    assertThat(same).isEqualTo(projection);
    assertThat(same.hashCode()).isEqualTo(projection.hashCode());
    assertThat(new TreeArtifactValueReference(new ParentReference(parent.payload), tree))
        .isNotEqualTo(projection);
    assertThat(new TreeArtifactValueReference(parent, tree("other"))).isNotEqualTo(projection);
    assertThat(parent.requests).isEqualTo(0);
    assertThat(parent.readers).isEqualTo(0);
  }

  @Test
  public void publicationChecksArtifactAndDoesNotAcknowledgeActionParent() {
    TreeArtifact tree = tree("tree");
    var parent = new ParentReference(value(tree));
    var projection = new TreeArtifactValueReference(parent, tree);
    projection.graphPublished(tree, IntVersion.of(1));
    assertThat(parent.publications).isEqualTo(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> projection.graphPublished(tree("other"), IntVersion.of(1)));
    assertThat(parent.publications).isEqualTo(0);
  }

  @Test
  public void missingProjectedTreeIsExplicitFailureAndParentLeaseStillCloses() {
    var parent = new ParentReference(value(tree("actual")));
    var projection = new TreeArtifactValueReference(parent, tree("missing"));
    try (var lease = projection.acquireResident()) {
      assertThat(assertThrows(SkyValueReference.UnavailableException.class, lease::value))
          .hasMessageThat()
          .contains("Cannot restore a tree artifact");
      assertThat(parent.readers).isEqualTo(1);
    }
    assertThat(parent.readers).isEqualTo(0);
    assertThat(parent.closes).isEqualTo(1);
  }

  @Test
  public void diagnosticResidencyDelegatesWithoutReadingOrLeasingParent() {
    for (var state : SkyValueReference.Residency.values()) {
      SkyValueReference parent =
          new SkyValueReference() {
            @Override
            public Residency residencyForDiagnostics() {
              return state;
            }

            @Override
            public Lease acquireResident() {
              throw new AssertionError("Diagnostic must not acquire parent");
            }

            @Override
            public ListenableFuture<Void> requestResident() {
              throw new AssertionError("Diagnostic must not hydrate parent");
            }

            @Override
            public SkyValue readBlocking() {
              throw new AssertionError("Diagnostic must not read parent");
            }

            @Override
            public void graphPublished(SkyKey key, Version version) {}
          };
      var projection = new TreeArtifactValueReference(parent, tree("tree"));
      assertThat(projection.residencyForDiagnostics()).isEqualTo(state);
    }
  }

  private static TreeArtifact tree(String path) {
    TreeArtifact tree =
        TreeArtifact.create(ROOT, ROOT.getExecPath().getRelative(path), OWNER.getActionLookupKey());
    tree.setGeneratingActionKey(OWNER);
    return tree;
  }

  private static ActionExecutionValue value(TreeArtifact tree) {
    return ActionExecutionValue.create(
        ImmutableMap.of(),
        ImmutableMap.of(tree, TreeArtifactValue.newBuilder(tree).build()),
        null,
        NestedSetBuilder.emptySet(Order.STABLE_ORDER));
  }

  private static final class ParentReference implements SkyValueReference {
    private final ActionExecutionValue payload;
    private final SettableFuture<Void> ready = SettableFuture.create();
    private boolean resident = true;
    private boolean hydrationStarted;
    private int readers;
    private int closes;
    private int requests;
    private int hydrations;
    private int publications;
    private int compatibilityReads;
    private int coldCompatibilityReads;
    private boolean failClose;
    private boolean scoped;
    private int scopeCloses;
    private final SettableFuture<Void> scopeRetired = SettableFuture.create();

    ParentReference(ActionExecutionValue payload) {
      this.payload = payload;
    }

    @Override
    public boolean usesReadScopes() {
      return scoped;
    }

    @Override
    @Nullable
    public ReadScope openReadScope() {
      if (!scoped) {
        return null;
      }
      return new ReadScope() {
        @Override
        public Lease acquireResident() {
          return ParentReference.this.acquireResident();
        }

        @Override
        public ListenableFuture<Void> requestResident() {
          return ParentReference.this.requestResident();
        }

        @Override
        public ListenableFuture<Void> closeAsync() {
          scopeCloses++;
          return Futures.nonCancellationPropagating(scopeRetired);
        }
      };
    }

    @Override
    @Nullable
    public Lease acquireResident() {
      if (!resident) {
        return null;
      }
      readers++;
      return new Lease() {
        private boolean closed;

        @Override
        public SkyValue value() {
          return payload;
        }

        @Override
        public void close() {
          if (!closed) {
            if (failClose) {
              throw new IllegalStateException("Injected parent lease close failure");
            }
            closed = true;
            readers--;
            closes++;
          }
        }
      };
    }

    @Override
    public ListenableFuture<Void> requestResident() {
      requests++;
      if (!hydrationStarted) {
        hydrationStarted = true;
        hydrations++;
      }
      return Futures.nonCancellationPropagating(ready);
    }

    void restore() {
      resident = true;
      ready.set(null);
    }

    @Override
    public void graphPublished(SkyKey key, Version version) {
      publications++;
    }

    @Override
    public SkyValue readBlocking() {
      compatibilityReads++;
      if (!resident) {
        coldCompatibilityReads++;
        restore();
      }
      return SkyValueReference.super.readBlocking();
    }
  }
}
