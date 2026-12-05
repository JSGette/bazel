#!/usr/bin/env bash
set -euo pipefail
test_timeout=${SKYWALKER_TEST_TIMEOUT-180}
if [[ ! $test_timeout =~ ^[1-9][0-9]*$ ]]; then
  printf 'SKYWALKER_TEST_TIMEOUT must be a positive integer: %s\n' "$test_timeout" >&2
  exit 2
fi
runtime=/mnt/skywalker-20261113
bootstrap=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/toolchains/bazel-9.3.2-linux-x86_64
jdk=$runtime/jdk25
user_root=$runtime/user-root
output_base=$runtime/candidate-output
repository_cache=$runtime/repository-cache
repository_contents=$runtime/repository-contents
disk_cache=$runtime/action-cache
startup_options=()
validation_options=()
if [[ -n ${SKYWALKER_VALIDATION_STATE:-} ]]; then
  state=$SKYWALKER_VALIDATION_STATE
  if [[ ! $state =~ ^/home/jgett/skywalker-validation-[A-Za-z0-9_-]+$ ]] ||
      [[ ! -d $state || $(readlink -e -- "$state") != "$state" ]]; then
    printf 'Invalid validation state directory: %s\n' "$state" >&2
    exit 2
  fi
  # The caller prepares this isolated directory; never redirect through existing links.
  for name in user-root output-base repository-cache repository-contents tmp test-tmp; do
    if [[ ! -d $state/$name || $(readlink -e -- "$state/$name") != "$state/$name" ]]; then
      printf 'Missing or noncanonical validation directory: %s/%s\n' "$state" "$name" >&2
      exit 2
    fi
  done
  user_root=$state/user-root
  output_base=$state/output-base
  repository_cache=$state/repository-cache
  repository_contents=$state/repository-contents
  disk_cache=
  export TMPDIR=$state/tmp
  startup_options+=("--host_jvm_args=-Djava.io.tmpdir=$state/tmp")
  validation_options+=(--local_resources=cpu=2 --local_test_jobs=1 "--test_tmpdir=$state/test-tmp")
fi
targets=("$@")
if (( ${#targets[@]} == 0 )); then
  targets=(//src/test/java/com/google/devtools/build/lib/buildtool:SkyWalkerConfiguredTargetPagingIntegrationTest)
fi
cd "$runtime/candidate-source"
exec "$bootstrap" --output_user_root="$user_root" \
  --output_base="$output_base" --server_javabase="$jdk" \
  --host_jvm_args=-Xmx1536m "${startup_options[@]}" test \
  "${targets[@]}" \
  --jobs=2 --local_resources=memory=3072 \
  --repository_cache="$repository_cache" \
  --repository_contents_cache="$repository_contents" \
  --disk_cache="$disk_cache" \
  --java_runtime_version=local_jdk --tool_java_runtime_version=local_jdk \
  --repo_env="JAVA_HOME=$jdk" --workspace_status_command=/bin/true \
  --worker_max_instances=Javac=1 --worker_max_instances=JavacTurbine=1 \
  --test_output=errors --test_timeout="$test_timeout" --noshow_progress --curses=no --color=no \
  "${validation_options[@]}"
