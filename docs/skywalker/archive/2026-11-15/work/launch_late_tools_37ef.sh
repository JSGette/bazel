#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
bundle=$work/results/skywalker-m3-wide-late-tools/37efb74c-late-tools-v1/frozen
digest=f1c6e2683edece6c0d0639a2a631b27fa0df8b07ab4acb8b867f03b17573e461
python3 -B -m unittest discover -s "$bundle" -p 'test_*.py'
python3 -B "$bundle/wide_late_tools_v1.py" check --bundle "$bundle" --bundle-sha256 "$digest"
state=/home/jgett/skywalker-validation-20261114
cd /mnt/skywalker-20261113/candidate-source
"$work/toolchains/bazel-9.3.2-linux-x86_64" --output_user_root="$state/user-root" \
  --output_base="$state/output-base" --server_javabase=/mnt/skywalker-20261113/jdk25 \
  --host_jvm_args=-Xmx1536m --host_jvm_args="-Djava.io.tmpdir=$state/tmp" shutdown
exec python3 -B "$bundle/wide_late_tools_v1.py" run --bundle "$bundle" --bundle-sha256 "$digest"
