// Copyright 2026 The Bazel Authors. All rights reserved.
// Licensed under the Apache License, Version 2.0. See the repository LICENSE.
// Build: cc -O2 -Wall -Wextra -Werror cgroup_launch.c -o cgroup_launch
// Linux-only: child placement at birth, with no PID migration fallback.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/magic.h>
#include <linux/sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

int main(int argc, char **argv) {
  if (argc < 4 || argv[2][0] != '-' || argv[2][1] != '-' || argv[2][2]) {
    fprintf(stderr, "usage: cgroup_launch CGROUP_DIRECTORY_FD -- COMMAND [ARG...]\n");
    return 125;
  }
  char *end;
  errno = 0;
  long descriptor = strtol(argv[1], &end, 10);
  if (errno || *end || descriptor < 0 || descriptor > 2147483647L) return 125;
  int fd = (int)descriptor;
  struct statfs fs;
  if (fstatfs(fd, &fs) || fs.f_type != CGROUP2_SUPER_MAGIC) {
    fprintf(stderr, "cgroup_launch: descriptor is not a cgroup v2 directory\n");
    return 125;
  }
  struct clone_args args = {
      .flags = CLONE_INTO_CGROUP,
      .exit_signal = SIGCHLD,
      .cgroup = (unsigned long long)fd,
  };
  pid_t child = (pid_t)syscall(SYS_clone3, &args, sizeof(args));
  if (child < 0) {
    perror("cgroup_launch: clone3(CLONE_INTO_CGROUP), no migration fallback");
    return 125;
  }
  if (child == 0) {
    close(fd);
    execvp(argv[3], argv + 3);
    perror("cgroup_launch: execvp");
    _exit(127);
  }
  close(fd);
  int status;
  while (waitpid(child, &status, 0) < 0) {
    if (errno != EINTR) {
      perror("cgroup_launch: waitpid");
      return 125;
    }
  }
  if (WIFEXITED(status)) return WEXITSTATUS(status);
  if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
  return 125;
}
