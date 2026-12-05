#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
state=/home/jgett/skywalker-validation-20261114
cd /mnt/skywalker-20261113/candidate-source
"$work/toolchains/bazel-9.3.2-linux-x86_64" --output_user_root="$state/user-root" \
 --output_base="$state/output-base" --server_javabase=/mnt/skywalker-20261113/jdk25 \
 --host_jvm_args=-Xmx1536m --host_jvm_args="-Djava.io.tmpdir=$state/tmp" shutdown
