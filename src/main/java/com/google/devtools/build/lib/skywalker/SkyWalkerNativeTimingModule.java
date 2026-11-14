// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
package com.google.devtools.build.lib.skywalker;

import com.google.devtools.build.lib.actions.NativeExecutionTrace;
import com.google.devtools.build.lib.buildtool.BuildRequest;
import com.google.devtools.build.lib.buildtool.BuildRequestOptions;
import com.google.devtools.build.lib.exec.ModuleActionContextRegistry;
import com.google.devtools.build.lib.runtime.BlazeModule;
import com.google.devtools.build.lib.runtime.CommandEnvironment;
import com.google.devtools.build.lib.server.FailureDetails.Execution;
import com.google.devtools.build.lib.server.FailureDetails.FailureDetail;
import com.google.devtools.build.lib.skyframe.SkyframeExecutor;
import com.google.devtools.build.lib.util.AbruptExitException;
import com.google.devtools.build.lib.util.DetailedExitCode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import javax.annotation.Nullable;

/**
 * Command lifetime for optional baseline/candidate native timing evidence.
 *
 * <p>The supported built-in local-sandbox cohort joins evaluation/action workers before
 * SkyframeExecutor.notifyCommandComplete and these afterCommand callbacks. Asynchronous plugin
 * actions that outlive that boundary are unsupported. The sink is detached only after that
 * quiescence; any event racing the drain invalidates it rather than being silently ignored.
 */
public final class SkyWalkerNativeTimingModule extends BlazeModule {
  @Nullable private SkyWalkerNativeTimingRecorder recorder;
  @Nullable private SkyframeExecutor executor;
  @Nullable private Path partial;
  @Nullable private Path destination;
  @Nullable private OutputStream unadoptedOutput;

  @Override
  public void beforeCommand(CommandEnvironment env) throws AbruptExitException {
    // A timed-out drain or ambiguous stream close remains owned across commands. Do not replace it.
    retire();
    BuildRequestOptions options = env.getOptions().getOptions(BuildRequestOptions.class);
    if (options == null || options.getSkyWalkerNativeTrace().isEmpty()) {
      return;
    }
    try {
      Path requested = Path.of(options.getSkyWalkerNativeTrace());
      destination =
          requested.isAbsolute()
              ? requested
              : Path.of(env.getWorkingDirectory().getPathString()).resolve(requested);
      destination = destination.toAbsolutePath().normalize();
      if (Files.exists(destination)) {
        throw new IOException("Native timing evidence destination already exists");
      }
      partial =
          destination.resolveSibling(destination.getFileName() + ".partial." + env.getCommandId());
      unadoptedOutput =
          Files.newOutputStream(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      recorder = new SkyWalkerNativeTimingRecorder(unadoptedOutput, env.getCommandId().toString());
      unadoptedOutput = null;
      executor = env.getSkyframeExecutor();
      recorder.start();
      executor.setNativeExecutionTrace(recorder);
    } catch (IOException | RuntimeException failure) {
      throw failure("Cannot start native timing evidence", failure);
    }
  }

  @Override
  public void registerActionContexts(
      ModuleActionContextRegistry.Builder builder, CommandEnvironment env, BuildRequest request) {
    if (recorder != null) {
      builder.register(NativeExecutionTrace.class, recorder);
    }
  }

  @Override
  public void afterCommand() throws AbruptExitException {
    retire();
  }

  private void retire() throws AbruptExitException {
    if (unadoptedOutput != null) {
      try {
        unadoptedOutput.close();
        unadoptedOutput = null;
      } catch (IOException | RuntimeException failure) {
        throw failure("Cannot retire native timing output", failure);
      }
    }
    SkyWalkerNativeTimingRecorder owned = recorder;
    if (owned == null) {
      return;
    }
    if (executor != null) {
      executor.setNativeExecutionTrace(null);
    }
    try {
      owned.close();
      // A visible final file requires both a complete footer and successful stream close. A failed
      // flush/close may leave a footer in .partial; that file is explicitly not qualified evidence.
      // Link publication is atomic and refuses an existing destination, unlike an atomic move
      // whose replace behavior is platform dependent. Both names are on the same filesystem.
      Files.createLink(destination, partial);
      Files.delete(partial);
    } catch (IOException | RuntimeException failure) {
      throw failure("Native timing evidence is incomplete", failure);
    } finally {
      if (owned.isTerminal()) {
        recorder = null;
        executor = null;
        partial = null;
        destination = null;
      }
    }
  }

  private static AbruptExitException failure(String message, Exception cause) {
    return new AbruptExitException(
        DetailedExitCode.of(
            FailureDetail.newBuilder()
                .setMessage(message + ": " + cause.getMessage())
                .setExecution(
                    Execution.newBuilder().setCode(Execution.Code.FILE_WRITE_IO_EXCEPTION))
                .build()));
  }
}
