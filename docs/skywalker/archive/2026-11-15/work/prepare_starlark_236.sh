#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
cd "$work/skywalker"
path=src/test/java/com/google/devtools/build/lib/skywalker/NativeStarlarkInfoCodecTest.java
/mnt/skywalker-20261113/jdk25/bin/java -jar /home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar --replace "$path"
python3 -B "$work/snapshot_overlay_linux.py" paging235 paging236 "$path"
python3 -B "$work/verify_frozen_mirror.py" paging236
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
exec bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging236-focused.log" \
 //src/test/java/com/google/devtools/build/lib/skywalker:NativeStarlarkInfoCodecTest \
 //src/test/java/com/google/devtools/build/lib/skywalker:NativeAnalysisObjectCodecsTest \
 //src/test/java/com/google/devtools/build/lib/skywalker:NativeConfiguredTargetValueCodecTest
