#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging237-regression.log" \
 //src/test/java/com/google/devtools/build/lib/packages:PackagesTests \
 //src/test/java/com/google/devtools/build/lib/packages:StarlarkProviderCodecTest \
 //src/test/java/com/google/devtools/build/lib/skywalker:NativeConfiguredTargetSerializationProbeTest
python3 -B "$work/capture_paging_results.py" paging237-regression --regression \
 --only lib/packages/PackagesTests --only lib/packages/StarlarkProviderCodecTest \
 --only lib/skywalker/NativeConfiguredTargetSerializationProbeTest
