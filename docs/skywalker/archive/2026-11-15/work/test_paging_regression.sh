#!/usr/bin/env bash
set -euo pipefail
runtime=/mnt/skywalker-20261113
bootstrap=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/toolchains/bazel-9.3.2-linux-x86_64
jdk=$runtime/jdk25
cd "$runtime/candidate-source"
exec "$bootstrap" --output_user_root="$runtime/user-root" \
  --output_base="$runtime/candidate-output" --server_javabase="$jdk" \
  --host_jvm_args=-Xmx1536m test \
  //src/test/java/com/google/devtools/build/skyframe:SkyframeTests \
  //src/test/java/com/google/devtools/build/lib/skyframe:SkyframeErrorProcessorTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerBuildIntegrationTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerDiscoveryOrderIntegrationTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerGraphRetentionIntegrationTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkymeldBuildIntegrationTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:BuildResultListenerIntegrationTest \
  //src/test/java/com/google/devtools/build/lib/outputfilter:OutputFilterTests \
  //src/test/java/com/google/devtools/build/lib/skywalker:all \
  --jobs=2 --local_resources=memory=3072 \
  --repository_cache="$runtime/repository-cache" \
  --repository_contents_cache="$runtime/repository-contents" \
  --disk_cache="$runtime/action-cache" \
  --java_runtime_version=local_jdk --tool_java_runtime_version=local_jdk \
  --repo_env="JAVA_HOME=$jdk" --workspace_status_command=/bin/true \
  --worker_max_instances=Javac=1 --worker_max_instances=JavacTurbine=1 \
  --test_output=errors --test_timeout=600 \
  --noshow_progress --curses=no --color=no
