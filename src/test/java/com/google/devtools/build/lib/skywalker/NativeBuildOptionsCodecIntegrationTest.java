// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import static com.google.common.truth.Truth.assertThat;

import com.google.devtools.build.lib.analysis.config.BuildOptions;
import com.google.devtools.build.lib.analysis.config.CoreOptions;
import com.google.devtools.build.lib.analysis.util.BuildViewTestCase;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecRegistry;
import com.google.devtools.build.lib.skyframe.serialization.ObjectCodecs;
import com.google.devtools.build.lib.skyframe.serialization.SerializationLimits;
import com.google.devtools.common.options.OptionDefinition;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Actual native target, trimmed filegroup, and Starlark execution-transition configurations. */
@RunWith(JUnit4.class)
public final class NativeBuildOptionsCodecIntegrationTest extends BuildViewTestCase {
  @Test
  public void nativeConfigurationsRestoreWithoutAnOptionsChecksumOrBaselineDependency()
      throws Exception {
    useConfiguration(
        "--compilation_mode=opt",
        "--define=probe=target",
        "--action_env=VALUE=target",
        "--host_action_env=VALUE=exec",
        "--test_arg=retained_only_in_target");
    scratch.file("probe/BUILD", "filegroup(name='files', srcs=['input.txt'])");
    scratch.file("probe/input.txt", "input");
    var target = getConfiguredTarget("//probe:files");
    assertThat(target).isNotNull();
    BuildOptions targetOptions = getTargetConfiguration().getOptions();
    BuildOptions execOptions = getExecConfiguration().getOptions();
    BuildOptions trimmedOptions = getConfiguration(target).getOptions();
    assertThat(execOptions.get(CoreOptions.class).getIsExec()).isTrue();
    assertThat(targetOptions.get(CoreOptions.class).getIsExec()).isFalse();
    var classes = ruleClassProvider.getFragmentRegistry().getOptionsClasses();
    var limits = new SerializationLimits(100000, 256, 64, 4096, 100000, 16L << 20);
    for (BuildOptions source : List.of(targetOptions, execOptions, trimmedOptions)) {
      for (boolean sharedCollections : new boolean[] {false, true}) {
        var bytes = new ByteArrayOutputStream();
        BuildOptions restored;
        if (sharedCollections) {
          NativeAnalysisObjectCodecs.create(
                  fileSystem, new NativeBuildOptionsCodec(classes, "a".repeat(64), true), limits)
              .serializeMemoizedToStream(source, bytes, 256);
          restored =
              (BuildOptions)
                  NativeAnalysisObjectCodecs.create(
                          fileSystem,
                          new NativeBuildOptionsCodec(classes, "a".repeat(64), true),
                          limits)
                      .deserializeMemoized(bytes.toByteArray());
        } else {
          var writer = codecs(new NativeBuildOptionsCodec(classes, "a".repeat(64)));
          writer.serializeMemoizedToStream(source, bytes, 256, limits.newAdmission());
          var reader = codecs(new NativeBuildOptionsCodec(classes, "a".repeat(64)));
          restored =
              (BuildOptions) reader.deserializeMemoized(bytes.toByteArray(), limits.newAdmission());
        }
        // Both fresh registries have no graph, options checksum cache, or remote service.
        assertThat(restored.checksum()).isEqualTo(source.checksum());
        assertThat(restored.getFragmentClasses())
            .containsExactlyElementsIn(source.getFragmentClasses());
        for (var type : source.getFragmentClasses()) {
          for (var definition : OptionDefinition.getOptionDefinitions(type)) {
            assertThat(definition.getValue(restored.get(type)))
                .isEqualTo(definition.getValue(source.get(type)));
          }
        }
        assertThat(restored.getStarlarkOptions()).isEqualTo(source.getStarlarkOptions());
      }
    }
  }

  private static ObjectCodecs codecs(NativeBuildOptionsCodec codec) {
    var registry = ObjectCodecRegistry.newBuilder().setAllowDefaultCodec(false);
    codec.registerWith(registry);
    return new ObjectCodecs(registry.build());
  }
}
