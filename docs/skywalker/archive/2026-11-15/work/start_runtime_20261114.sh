#!/usr/bin/env bash
set -euo pipefail
bash /mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/restore_runtime_20261114.sh
cd /mnt/skywalker-20261113/candidate-source
runuser -u jgett -- /mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/toolchains/bazel-9.3.2-linux-x86_64 \
  --output_user_root=/mnt/skywalker-20261113/user-root \
  --output_base=/mnt/skywalker-20261113/candidate-output \
  --server_javabase=/mnt/skywalker-20261113/jdk25 \
  --host_jvm_args=-Xmx1536m info release
