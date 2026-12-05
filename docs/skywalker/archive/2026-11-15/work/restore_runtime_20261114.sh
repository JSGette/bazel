#!/usr/bin/env bash
set -euo pipefail
image=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker-runtime.ext4
relocation=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-runtime-relocation.json
if test -f "$relocation"; then
  python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); assert d["status"] == "RELOCATED_VERIFIED_IMAGE"; assert d["linux_destination"] == "/mnt/e/CodexTaskStorage/SkyWalker-20261113/skywalker-runtime.ext4"; assert d["bytes"] == 85899345920' "$relocation"
  image=/mnt/e/CodexTaskStorage/SkyWalker-20261113/skywalker-runtime.ext4
fi
target=/mnt/skywalker-20261113
test -f "$image"
size=$(stat -c %s "$image")
test "$size" = 8589934592 || test "$size" = 34359738368 || test "$size" = 51539607552 || test "$size" = 68719476736 || test "$size" = 85899345920
test "$(readlink -m "$image")" = "$image"
if mountpoint -q "$target"; then
  device=$(findmnt -no SOURCE "$target")
  test "$(losetup -n -O BACK-FILE "$device")" = "$image"
  findmnt -no SOURCE,TARGET "$target"
else
  test -d "$target"
  test -z "$(find "$target" -mindepth 1 -maxdepth 1 -print -quit)"
  mount -o loop,noatime,nodev,nosuid "$image" "$target"
fi
test -f "$target/candidate-source/MODULE.bazel"
test -x "$target/binaries/skywalker-16bbe8e-linux-x86_64"
df -h "$target"
