#!/usr/bin/env bash
# Preserve the actual command exit status across the Windows/WSL boundary.
set -uo pipefail
script=$1
log=$2
shift 2
bash "$script" "$@" >"$log" 2>&1
status=$?
tail -120 "$log"
printf '\nSKYWALKER_COMMAND_EXIT=%s\n' "$status"
exit "$status"
