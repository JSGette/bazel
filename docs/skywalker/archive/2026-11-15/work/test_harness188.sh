#!/usr/bin/env bash
set -euo pipefail
cd /mnt/skywalker-20261113/candidate-source/scripts/skywalker
exec python3 -B -m unittest test_native_timing_v4 test_native_timing_v5 test_m3_normalizer_warm test_m3_wide_three_stream
