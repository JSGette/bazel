#!/usr/bin/env bash
set -euo pipefail
state=${SKYWALKER_VALIDATION_STATE:?dedicated validation state required}
if [[ $state != /home/jgett/skywalker-validation-20261114 ]]; then
  printf 'Unexpected validation state\n' >&2
  exit 2
fi
for name in user-root output-base repository-cache repository-contents tmp; do
  if [[ ! -d $state/$name || $(readlink -e -- "$state/$name") != "$state/$name" ]]; then
    printf 'Missing or noncanonical validation directory: %s/%s\n' "$state" "$name" >&2
    exit 2
  fi
done
runtime=/mnt/skywalker-20261113
bootstrap=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/toolchains/bazel-9.3.2-linux-x86_64
jdk=$runtime/jdk25
export TMPDIR=$state/tmp
cd "$runtime/candidate-source"
exec "$bootstrap" --output_user_root="$state/user-root" \
  --output_base="$state/output-base" --server_javabase="$jdk" \
  --host_jvm_args=-Xmx1536m --host_jvm_args="-Djava.io.tmpdir=$state/tmp" \
  build //src:bazel-dev --jobs=2 --local_resources=cpu=2 --local_resources=memory=3072 \
  --repository_cache="$state/repository-cache" \
  --repository_contents_cache="$state/repository-contents" --disk_cache= \
  --java_runtime_version=local_jdk --tool_java_runtime_version=local_jdk \
  --repo_env="JAVA_HOME=$jdk" --workspace_status_command=/bin/true \
  --worker_max_instances=Javac=1 --worker_max_instances=JavacTurbine=1 \
  --noshow_progress --curses=no --color=no
