#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
cd "$work/skywalker"
path=src/test/java/com/google/devtools/build/lib/skywalker/NativeConfiguredTargetSerializationProbeTest.java
/mnt/skywalker-20261113/jdk25/bin/java -jar /home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar --replace "$path"
python3 -B "$work/snapshot_overlay_linux.py" paging231 paging232 "$path"
python3 -B "$work/verify_frozen_mirror.py" paging232
exec bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging232-focused.log" \
  //src/test/java/com/google/devtools/build/lib/skywalker:NativeConfiguredTargetSerializationProbeTest
