#!/usr/bin/env bash
set -euo pipefail
parent=/sys/fs/cgroup/skywalker-20261114
test "$(stat -fc %T /sys/fs/cgroup)" = cgroup2fs
test ! -e "$parent"
grep -qw cpu /sys/fs/cgroup/cgroup.subtree_control
grep -qw memory /sys/fs/cgroup/cgroup.subtree_control
mkdir "$parent"
printf '+cpu +memory +pids\n' > "$parent/cgroup.subtree_control"
chown jgett:jgett "$parent" "$parent/cgroup.procs" "$parent/cgroup.threads" "$parent/cgroup.subtree_control"
printf 'Delegated task-owned parent: %s\n' "$parent"
cat "$parent/cgroup.controllers"
cat "$parent/cgroup.subtree_control"
