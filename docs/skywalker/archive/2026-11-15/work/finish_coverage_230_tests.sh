#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
bash "$work/run_logged.sh" "$work/test_paging_ct.sh" "$work/results/skywalker-paging/paging230-prerequisites.log" \
  //src/test/java/com/google/devtools/build/lib/skywalker:RunfilesAdmissionProfileTest \
  //src/test/java/com/google/devtools/build/lib/skyframe:SkyWalkerConfiguredTargetCensusTest \
  //src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerConfiguredTargetCensusIntegrationTest
python3 -B "$work/capture_paging_results.py" paging230-focused \
  --only lib/skywalker/NativeRunfilesIdentityAdapterTest \
  --only lib/skywalker/SkyWalkerRunfilesValuePagerTest \
  --only lib/skywalker/SkyWalkerActionValuePagerTest \
  --only lib/buildtool/SkyWalkerRunfilesProfileIntegrationTest
python3 -B "$work/capture_paging_results.py" paging230-prerequisites \
  --only lib/skywalker/RunfilesAdmissionProfileTest \
  --only lib/skyframe/SkyWalkerConfiguredTargetCensusTest \
  --only lib/buildtool/SkyWalkerConfiguredTargetCensusIntegrationTest
