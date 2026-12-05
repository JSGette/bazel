#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
cd "$work/skywalker"
paths=(src/test/java/com/google/devtools/build/lib/skywalker/NativeConfiguredTargetSerializationProbeTest.java src/test/java/com/google/devtools/build/lib/skywalker/BUILD)
/mnt/skywalker-20261113/jdk25/bin/java -jar /home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar --replace "${paths[0]}"
/home/jgett/bazel-multiworktree-20261031/local-tools/buildifier-8.2.1 "${paths[1]}"
python3 -B "$work/snapshot_overlay_linux.py" paging230 paging231 "${paths[@]}"
python3 -B "$work/verify_frozen_mirror.py" paging231
exec bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging231-focused.log" \
  //src/test/java/com/google/devtools/build/lib/skywalker:NativeConfiguredTargetSerializationProbeTest
