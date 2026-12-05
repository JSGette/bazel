#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
cd "$work/skywalker"
paths=(
src/main/java/com/google/devtools/build/lib/buildtool/BuildRequestOptions.java
src/main/java/com/google/devtools/build/lib/buildtool/BuildTool.java
src/main/java/com/google/devtools/build/lib/skyframe/BUILD
src/main/java/com/google/devtools/build/lib/skyframe/ConfiguredTargetFunction.java
src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java
src/main/java/com/google/devtools/build/lib/skyframe/SkyWalkerConfiguredTargetCensus.java
src/test/java/com/google/devtools/build/lib/skyframe/BUILD
src/test/java/com/google/devtools/build/lib/skyframe/SkyWalkerConfiguredTargetCensusTest.java
src/test/java/com/google/devtools/build/lib/buildtool/BUILD
src/test/java/com/google/devtools/build/lib/buildtool/SkyWalkerConfiguredTargetCensusIntegrationTest.java
)
java_files=()
build_files=()
for path in "${paths[@]}"; do
  if [[ $path == *.java ]]; then java_files+=("$path"); else build_files+=("$path"); fi
done
/mnt/skywalker-20261113/jdk25/bin/java -jar /home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar --replace "${java_files[@]}"
/home/jgett/bazel-multiworktree-20261031/local-tools/buildifier-8.2.1 "${build_files[@]}"
python3 -B "$work/snapshot_overlay_linux.py" paging228 paging229 "${paths[@]}"
python3 -B "$work/verify_frozen_mirror.py" paging229
exec bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging229-focused.log" \
  //src/test/java/com/google/devtools/build/lib/skyframe:SkyWalkerConfiguredTargetCensusTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerConfiguredTargetCensusIntegrationTest
