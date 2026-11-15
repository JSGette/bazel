// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableMap;
import com.google.common.testing.GcFinalization;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.collect.nestedset.Depset;
import com.google.devtools.build.lib.collect.nestedset.NestedSetBuilder;
import com.google.devtools.build.lib.collect.nestedset.NestedSetInterner;
import com.google.devtools.build.lib.packages.StarlarkInfo;
import com.google.devtools.build.lib.packages.StarlarkProvider;
import com.google.devtools.build.lib.skyframe.BzlLoadValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import net.starlark.java.eval.Starlark;
import net.starlark.java.eval.StarlarkList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native definitions, bounded fields and independent cold readers without a graph callback. */
@RunWith(JUnit4.class)
public final class NativeStarlarkInfoCodecTest extends BuildViewTestCase {
  private static final SerializationLimits LIMITS =
      new SerializationLimits(200000, 100000, 128, 65536, 2000000, 64L << 20);
  private static final BzlLoadValue.Key BZL =
      BzlLoadValue.keyForBuild(Label.parseCanonicalUnchecked("//provider:defs.bzl"));

  private NativeStarlarkInfoCodec codec() {
    return codec(LIMITS, 4 << 20, "ab".repeat(32));
  }

  private NativeStarlarkInfoCodec codec(SerializationLimits limits, int bytes, String runtime) {
    return new NativeStarlarkInfoCodec(
        fileSystem,
        ruleClassProvider.getFragmentRegistry().getOptionsClasses(),
        runtime,
        limits,
        bytes);
  }

  private void fixture() throws Exception {
    scratch.file("provider/source.txt", "source");
    scratch.file(
        "provider/defs.bzl",
        """
        Schema = provider(fields = ["items", "alias", "nested", "missing", "none"])
        Loose = provider()
        Empty = provider(fields = [])
        def _forbidden_init(**kwargs):
            fail("provider initializer must not run during restoration")
        Guarded, raw_guarded = provider(
            fields = ["empty", "label", "items", "alias", "missing", "none", "enabled"],
            init = _forbidden_init)
        def _impl(ctx):
            files = depset(ctx.files.srcs)
            nested = Loose(items = files, alias = files, marker = "persisted", enabled = True)
            labels = depset([ctx.label])
            return [Schema(items = files, alias = files, nested = nested, none = None), Empty(),
                    raw_guarded(empty = depset(), label = ctx.label, items = labels,
                                alias = labels, none = None, enabled = False)]
        sample = rule(implementation = _impl, attrs = {"srcs": attr.label_list(allow_files = True)})
        """);
    scratch.file(
        "provider/BUILD",
        "load(\":defs.bzl\", \"sample\")",
        "sample(name = \"sample\", srcs = [\"source.txt\"])");
  }

  private StarlarkInfo nativeInfo() throws Exception {
    return (StarlarkInfo)
        getConfiguredTarget("//provider:sample").get(new StarlarkProvider.Key(BZL, "Schema"));
  }

  private ImmutableMap<BzlLoadValue.Key, BzlLoadValue> definitions() throws Exception {
    return ImmutableMap.of(
        BZL, (BzlLoadValue) skyframeExecutor.getEvaluator().getExistingValue(BZL));
  }

  private byte[] encode(
      NativeStarlarkInfoCodec codec,
      StarlarkInfo info,
      ImmutableMap<BzlLoadValue.Key, BzlLoadValue> definitions)
      throws Exception {
    var output = new ByteArrayOutputStream();
    codec.write(info, definitions, output);
    return output.toByteArray();
  }

  @Test
  public void nativeSchemaAndSchemalessFieldsRestoreWithFreshDefinitionAndAliases()
      throws Exception {
    fixture();
    var original = nativeInfo();
    var oldDefinitions = definitions();
    byte[] bytes = encode(codec(), original, oldDefinitions);
    initializeSkyframeExecutor();
    nativeInfo();
    var fresh = definitions();
    assertThat(fresh.get(BZL)).isNotSameInstanceAs(oldDefinitions.get(BZL));
    assertThat(fresh.get(BZL).getTransitiveDigest())
        .isEqualTo(oldDefinitions.get(BZL).getTransitiveDigest());
    var restored = codec().read(bytes, fresh);
    assertThat(restored).isNotSameInstanceAs(original);
    assertThat(restored.getProvider())
        .isSameInstanceAs(fresh.get(BZL).getModule().getGlobal("Schema"));
    assertThat(restored.getProvider()).isNotSameInstanceAs(original.getProvider());
    assertThat(restored.getValue("none")).isSameInstanceAs(Starlark.NONE);
    assertThat(restored.getValue("missing")).isNull();
    var nested = (StarlarkInfo) restored.getValue("nested");
    assertThat(nested.getProvider())
        .isSameInstanceAs(fresh.get(BZL).getModule().getGlobal("Loose"));
    assertThat(nested.getValue("marker")).isEqualTo("persisted");
    assertThat(nested.getValue("enabled")).isEqualTo(true);
    var files = ((Depset) restored.getValue("items")).getSet();
    assertThat(files).isSameInstanceAs(((Depset) restored.getValue("alias")).getSet());
    assertThat(files).isSameInstanceAs(((Depset) nested.getValue("items")).getSet());
    assertThat(nested.getValue("items")).isSameInstanceAs(nested.getValue("alias"));
    assertThat(files.toList())
        .containsExactlyElementsIn(((Depset) original.getValue("items")).getSet().toList());
    assertThat(files.toList().getFirst())
        .isNotSameInstanceAs(((Depset) original.getValue("items")).getSet().toList().getFirst());
    assertThat(((Depset) restored.getValue("items")).getSet(Artifact.class))
        .isSameInstanceAs(files);
    assertThat(codec().read(bytes, fresh)).isNotSameInstanceAs(restored);
  }

  @Test
  public void missingAndChangedDefinitionsFailBeforeRestoringFields() throws Exception {
    fixture();
    var original = nativeInfo();
    var old = definitions();
    byte[] bytes = encode(codec(), original, old);
    var missing =
        assertThrows(
            NativeStarlarkInfoCodec.MissingDefinitionException.class,
            () -> codec().read(bytes, ImmutableMap.of()));
    assertThat(missing.key()).isEqualTo(BZL);
    scratch.overwriteFile(
        "provider/defs.bzl",
        "Schema = provider(fields = ['changed'])",
        "def _impl(ctx):",
        "    return [Schema(changed = 'new')]",
        "sample = rule(implementation = _impl, attrs = {'srcs': attr.label_list(allow_files ="
            + " True)})");
    initializeSkyframeExecutor();
    nativeInfo();
    var changed = definitions();
    assertThat(changed.get(BZL).getTransitiveDigest())
        .isNotEqualTo(old.get(BZL).getTransitiveDigest());
    assertThat(assertThrows(SerializationException.class, () -> codec().read(bytes, changed)))
        .hasMessageThat()
        .contains("transitive digest changed");
    assertThrows(SerializationException.class, () -> encode(codec(), original, changed));
    // A failed operation never poisons another operation or a still-valid explicit definition.
    assertThat(codec().read(bytes, old).getValue("none")).isSameInstanceAs(Starlark.NONE);
  }

  @Test
  public void rejectsUnregisteredFieldShapesAndOversizedTables() throws Exception {
    fixture();
    nativeInfo();
    var defs = definitions();
    var provider = (StarlarkProvider) defs.get(BZL).getModule().getGlobal("Loose");
    var unsupported =
        StarlarkInfo.create(provider, ImmutableMap.of("list", StarlarkList.immutableOf("x")));
    assertThrows(SerializationException.class, () -> encode(codec(), unsupported, defs));
    var fields = ImmutableMap.<String, Object>builder();
    for (int i = 0; i < 1025; i++) {
      fields.put("field" + i, "x");
    }
    var oversized = StarlarkInfo.create(provider, fields.buildOrThrow());
    assertThrows(SerializationException.class, () -> encode(codec(), oversized, defs));
    var supported = StarlarkInfo.create(provider, ImmutableMap.of("small", "x"));
    assertThat(codec().read(encode(codec(), supported, defs), defs).getValue("small"))
        .isEqualTo("x");
  }

  @Test
  public void enforcesRecordAllocationDepthAndRuntimeBounds() throws Exception {
    fixture();
    var info = nativeInfo();
    var defs = definitions();
    byte[] bytes = encode(codec(), info, defs);
    assertThrows(
        SerializationException.class, () -> codec(LIMITS, 256, "ab".repeat(32)).read(bytes, defs));
    assertThrows(Exception.class, () -> encode(codec(LIMITS, 256, "ab".repeat(32)), info, defs));
    var tiny = new SerializationLimits(200000, 100000, 128, 65536, 2000000, 1024);
    assertThrows(
        SerializationException.class,
        () -> codec(tiny, 4 << 20, "ab".repeat(32)).read(bytes, defs));
    assertThrows(
        SerializationException.class,
        () -> codec(LIMITS, 4 << 20, "cd".repeat(32)).read(bytes, defs));
    assertThrows(
        SerializationException.class,
        () -> codec().read(Arrays.copyOf(bytes, bytes.length - 1), defs));
    var provider = (StarlarkProvider) defs.get(BZL).getModule().getGlobal("Loose");
    StarlarkInfo deep = StarlarkInfo.create(provider, ImmutableMap.of("value", "end"));
    for (int i = 0; i < 20; i++) {
      deep = StarlarkInfo.create(provider, ImmutableMap.of("value", deep));
    }
    byte[] deepBytes = encode(codec(), deep, defs);
    var shallow = new SerializationLimits(200000, 100000, 8, 65536, 2000000, 64L << 20);
    assertThrows(
        SerializationException.class,
        () -> codec(shallow, 4 << 20, "ab".repeat(32)).read(deepBytes, defs));
  }

  private record ColdFields(
      byte[] bytes,
      WeakReference<StarlarkInfo> info,
      WeakReference<Depset> depset,
      WeakReference<Object> children) {}

  private ColdFields forget(
      NativeStarlarkInfoCodec codec, ImmutableMap<BzlLoadValue.Key, BzlLoadValue> defs)
      throws Exception {
    var provider = (StarlarkProvider) defs.get(BZL).getModule().getGlobal("Loose");
    var shared = NestedSetBuilder.<String>stableOrder().add("a").add("b").build();
    var left = NestedSetBuilder.<String>stableOrder().add("left").addTransitive(shared).build();
    var right = NestedSetBuilder.<String>stableOrder().add("right").addTransitive(shared).build();
    var set =
        NestedSetBuilder.<String>stableOrder().addTransitive(left).addTransitive(right).build();
    var depset = Depset.of(String.class, set);
    var info = StarlarkInfo.create(provider, ImmutableMap.of("items", depset, "alias", depset));
    return new ColdFields(
        encode(codec, info, defs),
        new WeakReference<>(info),
        new WeakReference<>(depset),
        new WeakReference<>(set.getChildren()));
  }

  @Test
  public void codecDoesNotRetainOriginalProviderFieldsAndPreservesColdDiamond() throws Exception {
    fixture();
    nativeInfo();
    var defs = definitions();
    var codec = codec();
    var cold = forget(codec, defs);
    // Bazel's ordinary strong interner owns built nested-set arrays independently of this codec.
    // Release that native cache explicitly before the cold proof; retain the codec and definitions.
    NestedSetInterner.clear();
    GcFinalization.awaitClear(cold.info());
    GcFinalization.awaitClear(cold.depset());
    GcFinalization.awaitClear(cold.children());
    var restored = codec.read(cold.bytes(), defs);
    var set = ((Depset) restored.getValue("items")).getSet();
    assertThat(restored.getValue("items")).isSameInstanceAs(restored.getValue("alias"));
    assertThat(set.toList()).containsExactly("a", "b", "left", "right");
    var children = (Object[]) set.getChildren();
    assertThat(((Object[]) children[0])[0]).isSameInstanceAs(((Object[]) children[1])[0]);
  }

  @Test
  public void emptyAndLargeSchemasKeepOmittedFieldsAndNeverExecuteInitializer() throws Exception {
    fixture();
    var target = getConfiguredTarget("//provider:sample");
    var defs = definitions();
    for (String name : new String[] {"Empty", "Guarded"}) {
      var original = (StarlarkInfo) target.get(new StarlarkProvider.Key(BZL, name));
      var restored = codec().read(encode(codec(), original, defs), defs);
      assertThat(restored.getClass()).isEqualTo(original.getClass());
      assertThat(restored.getProvider()).isSameInstanceAs(original.getProvider());
      assertThat(restored.getFieldNames())
          .containsExactlyElementsIn(original.getFieldNames())
          .inOrder();
      if (name.equals("Guarded")) {
        assertThat(restored.getValue("missing")).isNull();
        assertThat(restored.getValue("none")).isSameInstanceAs(Starlark.NONE);
        assertThat(restored.getValue("enabled")).isEqualTo(false);
        assertThat(((Depset) restored.getValue("empty")).getSet().isEmpty()).isTrue();
        var labels = ((Depset) restored.getValue("items")).getSet(Label.class);
        assertThat(labels.toList()).containsExactly(restored.getValue("label"));
        assertThat(labels).isSameInstanceAs(((Depset) restored.getValue("alias")).getSet());
      }
    }
  }
}
