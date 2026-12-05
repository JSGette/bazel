# SkyWalker environment inventory — read-only inspection, 2026-11-13

No build, mount, cleanup or process shutdown was performed. Repository guidance was read; Bazel requires separate output bases, Datadog builds must use its Bazel/tooling rather than raw Go commands.

## Immediate constraints
Ubuntu WSL2, kernel6.6.87.2, x86_64,32CPUs,20.97GB RAM. At inspection only2.85GB available and ~10.28GB shared/tmpfs use. Linux ext4 /:251G total,238G used,~235MB available (100%). Windows C:~125GB free. Unrelated Datadog cgo vanilla/fork and rules_go builds are active. Their /dev/shm/codex-datadog-cgo-20261113 tree is in use. Do not stop them or use their mutable output bases. Performance measurements must be HOLD until a quiet isolated scope exists; D-drive task-owned storage is a possible build location.

Cgroupv2 controllers cpu/memory/io/cpuset present. Our WSL process is in /init.scope; root controller files are not writable as the current user. Dedicated scope/delegation has not been established. Prior shared-eval scripts used2CPU/10GiB scopes. /mnt/shared-evaluation-20261107 currently exists but is empty/unmounted. Its backing image was /mnt/d/Codex/shared-evaluation-20261107/work/runtime.ext4; do not recreate it with setup-storage.sh.

## Ready runtimes
- Stock9.3.1 binary: /home/jgett/.cache/bazelisk/downloads/sha256/7f775b54bbec487efaf0f49ccda1d2ed02cd34f582edfdd6aeeec76e39ef585c/bin/bazel. Copy also /home/jgett/bazel-multiworktree-20261031/local-tools/bazel-9.3.1. ZIP build-label verified9.3.1. Current SkyWalker source .bazelversion asks9.3.2; root owns obtaining/pinning it.
- Stock9.1.0 cached under /home/jgett/.cache/bazelisk/downloads/sha256/a667454f3f4f8878df8199136b82c199f6ada8477b337fae3b1ef854f01e4e2f/bin/bazel.
-9.3.1 embedded runtime Java25.0.2, install key1fa1a41c88a552221379e9a42f282033; extracted matching runtime /mnt/c/Users/jgett/Documents/Codex/2026-11-13/so-x20/work/build/bazel/install/1fa1a41c88a552221379e9a42f282033/embedded_tools/jdk. Trimmed runtime lacks jdk.compiler.
- Full JDK25.0.4 (Zulu25.36+15-CA), includes javac/jdk.compiler: /home/jgett/skycache-20261029/vanilla-build-output/external/rules_java++toolchains+remotejdk25_linux. Copies under patched-build-output and /home/jgett/bazel-multiworktree-20261031/control/output-base/external/rules_java++toolchains+remotejdk25_linux.
- Current active Datadog Go SDK: /dev/shm/codex-datadog-cgo-20261113/bench-fork/external/rules_go++go_sdk+go_work_sdk; VERSION go1.26.10. This is an active task's artifact, not a new SkyWalker pin.
- No java/go/bazel/cargo on plain WSL PATH; /usr/bin/python3 is3.12; gcc/g++13 available; /usr/bin/time and systemd-run available; perf absent. /home/jgett/.local/bin/bazelisk exists but isn't on plain invocation PATH.

## Existing source/binary reuse
- Windows latest historical shared-evaluation checkout: C:/Users/jgett/Documents/Codex/2026-11-07/i-ha/work/bazel at567d97e77da7f90f5def4c12d8a007245d9fb949, jsgette/shared-evaluation-gates-20261107, tracked state clean. Use Windows Git: its .git worktree pointer contains Windows paths and fails under WSL Git.
- Active Datadog checkout i-wan/work/datadog-agent at5eb0455dd3bee9a8b08b4e9926fa308b49ea02cd, codex/cgo-fork-validation, MODULE.bazel.lock modified. Active rules_go base at5b1d4e7675ce1863f263760110551ab7ac1b1f55, codex/prelink-go12610, clean; rules_go-datadog worktree atc8b0ddb76d25d969345bd28a5dd9de36e3aa5e5f, codex/datadog-cgo-validation, tracked state clean. Preserve all active task state.
- /home/jgett/bazel-multiworktree-20261031/bazel:4f4b44b5a2c1780cdbb0215c4556de39d0f0a995, jsgette/native-multi-worktree-mvp, clean. Datadog beside it:a83c9fa5161b775ed24b1df825db4817ea562a89, clean.
- /home/jgett/skyframe-upstream-20261028/bazel:fe2457fa9235bb3d1e9221f76c258db6ac7b58db, skyframe-memory-compute, clean. Datadog:d0a610293d5bc7c5cffcf82507e1250ac6760375, clean. bin/ contains vanilla-recovery-validated and opt/combined variants.
- /home/jgett/skycache-20261029/bazel:a23ae68903f03f08ce83dcf1be85cdff54bb1eeb, skycache-tiered-audit-20261029, DIRTY across37 source/test/docs paths; preserve.
- /home/jgett/skycache-20261029/bazel-vanilla:a5c50fcb65841b505ec72840d83381a704e70afa, clean detached. Datadog:c20cfc1c158a71fab3be6e53515d1a18cfb0b220, clean detached.
- /home/jgett/skycache-20261029/bin/{bazel-vanilla,bazel-skycache,bazel-skycache-safe-subset}: historical binaries, embedded full Java27, no_version build label. Cannot substitute for current86c127... upstream.
- /home/jgett/bazel-multiworktree-20261031/native-mvp/{bazel,bazel-native,bazel-native-final,bazel-payload-reuse}, control/bazel-control exist. Source bazel-bin currently points to control/output-base; do not infer its provenance from the source checkout branch alone.
- No already-built86c127... binary was located in this pass.

## Reusable exact workload/harness sources
Current historical harness sources (read-only) are:
C:/Users/jgett/Documents/Codex/2026-11-07/i-ha/work/bazel/docs/jsgette/measurements/shared-evaluation-2026-11-07/harness/{baseline.py,fixture.py,native_comparison.py,m0_diagnostics.py}.
Other scripts in i-ha/work record immutable source bundles, scoped builds, CPU/PSS and cgroup accounting. Avoid copying cleanup/mount scripts into the new harness.

Normalizer exact source pin85ad968bca856fa3d4e07b4d8e11961dabe6866f; target //pkg/networkdevice/profile/profiledefinition/normalize_cmd:normalize_cmd. Historical required flags: --incompatible_autoload_externally= --@rules_go//go/config:pure=true. Baseline startup: --ignore_all_rc_files --output_user_root=OWNED_INSTALL --output_base=OWNED_BASE --host_jvm_args=-XmxHEAPm --host_jvm_args=-XX:ActiveProcessorCount=JOBS. Build had --jobs=JOBS --loading_phase_threads=JOBS --local_resources=cpu=JOBS --local_resources=memory=MB --worker_max_instances=1 --repository_cache=CACHE --remote_cache= --remote_executor= --bes_backend= --bes_results_url= --disk_cache=CACHE --lockfile_mode=off --experimental_convenience_symlinks=ignore --experimental_record_skyframe_metrics --build_event_json_file=BEP --profile=PROFILE --nobuild_event_json_file_path_conversion.

The historical N1 launch command is preserved in i-ha/work/commands/n1-vanilla-v6.json; it points into the currently unmounted runtime, so is NOT executable as-is. It used baseline.py --mode vanilla --cache-state restart --serial-restart-preparation --require-cgroup --clients1 --scenario identical, with shared action disk cache. N10 equivalent is n10-vanilla-v5.json.

Active cgo fixture/commands are under C:/Users/jgett/Documents/Codex/2026-11-07/i-wan/work/reports/datadog-cgo-20261113, with validation.bazelrc, targets.txt, compare_native_edit.py and native_edit.py. Targets include //pkg/util/xc:xc, //pkg/zstd:zstd_test, //pkg/util/system:system_test, //pkg/dyninst/trietest:trietest_test_bpf, //pkg/collector/aggregator:aggregator_test, //pkg/collector/sharedlibrary/ffi:ffi_test_sharedlibrarycheck, //pkg/util/compression/impl-zstd:impl-zstd_test, //comp/core/workloadmeta/collectors/internal/podman:podman_test_podman, //cmd/trace-agent:trace-agent-heroku. Its rules_go override and Cache & Carry endpoint are specific to that active task; do not import them into performance controls accidentally.

Inventory limitation: Windows-mounted repository git status can be slow; use native Windows git for .git worktree-pointer compatibility. The old Linux snapshots above were status-checked with GIT_OPTIONAL_LOCKS=0. No baseline performance pass or isolated environment is established by this inventory.

