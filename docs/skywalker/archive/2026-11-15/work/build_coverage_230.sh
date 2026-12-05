#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
export SKYWALKER_VALIDATION_STATE=/home/jgett/skywalker-validation-20261114
python3 -B "$work/verify_build_mirror.py" "$work/results/skywalker-paging/paging230-git-mirror-verification.json"
bash "$work/run_logged.sh" "$work/build_validation_binary.sh" "$work/results/skywalker-paging/paging230-binary-build.log"
python3 -B "$work/capture_validation_binary.py" paging230
