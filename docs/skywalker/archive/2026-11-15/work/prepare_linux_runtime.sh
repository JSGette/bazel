#!/usr/bin/env bash
set -euo pipefail
image=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker-runtime.ext4
mountpoint=/mnt/skywalker-20261113
expected=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker-runtime.ext4
test "$(readlink -m "$image")" = "$expected"
if mountpoint -q "$mountpoint"; then
  findmnt -no SOURCE,TARGET "$mountpoint"
  exit 0
fi
if test -e "$image"; then
  echo "Refusing to format existing runtime image: $image" >&2
  exit 1
fi
python3 - "$image" <<'PY'
import os, sys
fd = os.open(sys.argv[1], os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
try:
    os.ftruncate(fd, 32 * 1024**3)
finally:
    os.close(fd)
PY
mkfs.ext4 -q -F -m 0 "$image"
mkdir -p "$mountpoint"
mount -o loop,noatime,nodev,nosuid "$image" "$mountpoint"
chown jgett:jgett "$mountpoint"
df -h "$mountpoint"
