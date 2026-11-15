// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.buildtool;

import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.buildtool.util.BuildIntegrationTestCase;
import com.google.devtools.common.options.OptionsParsingException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Native census coverage includes rules bypassing the filegroup publisher. */
@RunWith(JUnit4.class)
public final class SkyWalkerConfiguredTargetCensusIntegrationTest extends BuildIntegrationTestCase {
  private static final String PREFIX = "SKYWALKER_CONFIGURED_TARGET_CENSUS ";

  private void enableCensus() {
    addOptions(
        "--experimental_skywalker",
        "--experimental_skywalker_target_window=1",
        "--experimental_skywalker_configured_target_census",
        "--experimental_skywalker_paging_budget_bytes=16777216",
        "--noenforce_project_configs",
        "--spawn_strategy=standalone",
        "--genrule_strategy=standalone");
  }

  private void writeFixture() throws Exception {
    write("census/input.txt", "scalar-census-payload");
    write(
        "census/defs.bzl",
        """
        ProbeInfo = provider(fields = ["payload"])
        def _impl(ctx):
            out = ctx.actions.declare_file(ctx.label.name + ".out")
            ctx.actions.write(out, "native-census-output")
            return [DefaultInfo(files = depset([out])),
                    ProbeInfo(payload = struct(files = depset(ctx.files.srcs)))]
        probe = rule(implementation = _impl,
                     attrs = {"srcs": attr.label_list(allow_files = True)})
        """);
    write(
        "census/BUILD",
        "load(':defs.bzl', 'probe')",
        "filegroup(name='files', srcs=['input.txt'])",
        "probe(name='custom', srcs=[':files'])",
        "genrule(name='copy', srcs=[':custom'], outs=['copy.out'], cmd='cat $(SRCS) > $@')");
  }

  private List<JsonObject> records() {
    var records = new ArrayList<JsonObject>();
    for (var event : events.collector()) {
      if (event.getMessage().startsWith(PREFIX)) {
        records.add(
            JsonParser.parseString(event.getMessage().substring(PREFIX.length()))
                .getAsJsonObject());
      }
    }
    return records;
  }

  /** Decode length-prefixed scalar fields, rather than relying on substring matches. */
  private static List<String> fields(String signature) {
    var fields = new ArrayList<String>();
    int cursor = 0;
    while (cursor < signature.length()) {
      int colon = signature.indexOf(':', cursor);
      int length = Integer.parseInt(signature.substring(cursor, colon));
      fields.add(signature.substring(colon + 1, colon + 1 + length));
      cursor = colon + 1 + length;
    }
    return fields;
  }

  @Test(timeout = 120000)
  public void freshNativeAndStarlarkProvidersCountWithoutNativePublisher() throws Exception {
    enableCensus();
    writeFixture();
    assertThat(buildTarget("//census:copy").getSuccess()).isTrue();
    var rules = new ArrayList<String>();
    var starlarkKeys = new ArrayList<List<String>>();
    int summaries = 0;
    for (var record : records()) {
      if (record.get("type").getAsString().equals("summary")) {
        summaries++;
        String counters = record.get("counters").getAsString();
        for (String counter :
            List.of(
                "omittedProviders",
                "unknownKeys",
                "invalidNativeValues",
                "truncatedSignatures",
                "budgetSkipped")) {
          assertThat(counters).contains(counter + "=0,");
        }
        assertThat(counters).contains("overflow=false, closed=true");
        assertThat(record.get("reservation_bytes").getAsLong()).isEqualTo(8L << 20);
      } else {
        var decoded = fields(record.get("signature").getAsString());
        if (decoded.getFirst().equals("rule")) {
          rules.add(decoded.get(1));
        }
        if (decoded.getFirst().equals("provider") && decoded.get(3).equals("starlark")) {
          starlarkKeys.add(decoded);
        }
      }
    }
    assertThat(summaries).isEqualTo(1);
    assertThat(rules).containsAtLeast("filegroup", "probe", "genrule");
    assertThat(
            starlarkKeys.stream()
                .anyMatch(
                    key ->
                        key.get(5).equals("census")
                            && key.get(6).equals("defs.bzl")
                            && key.get(7).equals("ProbeInfo")))
        .isTrue();
    // Changing the root proves the command's fixed reservation has been released.
    getSkyframeExecutor().configureSkyWalkerPagingBudget(32L << 20);
    events.clear();
    setupOptions();
    addOptions("--experimental_skywalker", "--noenforce_project_configs");
    assertThat(buildTarget("//census:copy").getSuccess()).isTrue();
    assertThat(records()).isEmpty();
  }

  @Test(timeout = 120000)
  public void defaultDoesNotCollectOrEmitRecords() throws Exception {
    writeFixture();
    addOptions("--experimental_skywalker", "--noenforce_project_configs");
    assertThat(buildTarget("//census:copy").getSuccess()).isTrue();
    assertThat(records()).isEmpty();
  }

  @Test(timeout = 120000)
  public void insufficientBudgetFailsBeforeLoading() throws Exception {
    enableCensus();
    addOptions("--experimental_skywalker_paging_budget_bytes=16777215");
    write("census/BUILD", "fail('must not load')");
    var failure = assertThrows(OptionsParsingException.class, () -> buildTarget("//census:copy"));
    assertThat(failure).hasMessageThat().contains("at least 16777216 paging-budget bytes");
    assertThat(records()).isEmpty();
  }

  @Test(timeout = 120000)
  public void censusRequiresSkyWalkerBeforeLoading() throws Exception {
    enableCensus();
    addOptions("--noexperimental_skywalker");
    write("census/BUILD", "fail('must not load')");
    var failure = assertThrows(OptionsParsingException.class, () -> buildTarget("//census:copy"));
    assertThat(failure).hasMessageThat().contains("Configured-target census requires SkyWalker");
    assertThat(records()).isEmpty();
  }
}
