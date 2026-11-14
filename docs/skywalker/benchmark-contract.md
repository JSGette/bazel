# SkyWalker M0 benchmark contract
This harness establishes reproducible functional controls and evidence capture. It does **not** claim that M0 economics or M1–M3 are passed. The runtime, causal no-phase latch, byte admission, semantic identity coverage and durable lifetime gates need their own measured evidence.

## Frozen identities

- Source baseline: `86c127470f4b0ab25a066788d8436e5cde1e9a0d`.
- Released compatibility/control: Bazel 9.3.2, matching this checkout's .bazelversion.
- Linux release binary SHA256: `2e14c55c298752d71e8a0bbd762665ffce5966c9ad00ec5d1a8b82a58e7bfa06`.
- 9.3.1 is a separately named legacy control, never a silent substitute.
- The manifest generator records actual binary hashes. Upstream Skymeld, upstream Skymeld+DFS, candidate off, and candidate on become available when their actual binaries are supplied. Candidate source identity defaults to unknown; use `--candidate-source-revision` and `--candidate-source-manifest` to record the exact caller-supplied revision and immutable build-manifest digest. The runner checks that manifest before and after execution. Those fields record the build workflow's provenance claim; hashing a binary does not itself prove which source produced it. Dirty patches/new files must be archived by that workflow.

Commands execute as argv arrays, never shell-built strings. Output roots and fixture roots must be new. The runner never deletes a user directory, drops OS caches, mounts storage or shuts down a foreign daemon. Shutdown uses only the binary and output base created for that arm.

Every matched baseline/candidate command passes --noenforce_project_configs. Lazy PROJECT.scl enforcement is not implemented in the prototype; the candidate rejects the currently enabled upstream default. This is an explicit compatibility exclusion, applied equally to controls, not a candidate-only silent default change.

## Running the functional controls

Linux/WSL, from the repository root (replace paths for another machine):

```sh
python3 -B scripts/skywalker/fixtures.py \
  --root /mnt/skywalker-20261113/fixtures/native-root --size 4

python3 -B scripts/skywalker/make_manifest.py \
  --workspace /mnt/skywalker-20261113/fixtures/native-root \
  --release /mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/toolchains/bazel-9.3.2-linux-x86_64 \
  --output /mnt/skywalker-20261113/m0-release-explicit.json

python3 -B scripts/skywalker/benchmark.py \
  --manifest /mnt/skywalker-20261113/m0-release-explicit.json \
  --output-root /mnt/skywalker-20261113/evidence/m0-release-explicit \
  --mode functional

python3 -B -m unittest discover -s scripts/skywalker -p test_benchmark.py -v
```

Generate a separate fixture with --no-root-build and a manifest with --case recursive_exclusion. This genuinely omits a root BUILD file. Negative patterns exclude a valid package containing an action that fails if executed. The custom Starlark rule registers an unused failing action; only its requested DefaultInfo output may be built. Chain and diamond outputs have independent expected byte hashes. Generated outputs feed later genrules.

For Windows orchestration, invoke the runner with native Windows --manifest/--output-root paths and --wsl Ubuntu. It translates those two paths and its own script path using wslpath, then runs Linux Python. Binary/workspace paths **inside** the manifest must already be Linux paths. The fixture generator, pure protocol tests and summary tools also work in native Python. Actual genrule shell execution uses Linux/WSL in this first implementation.

The four required oracle fault tests are separately named: wrong output; duplicate actual producer; missed package addition; omitted live helper accounting. The duplicate test actually launches two producer subprocesses for the shared diamond output. The package test creates an added-package variant, verifies the positive case, then rejects a candidate that omits the new member. The process-accounting test starts a real live helper, preserves its observed identity, deliberately drops its metric row and requires rejection. Additional tests reject missing/undemanded outputs, changed source/binary pins, malformed/incomplete BEP, unsafe output paths and blocked performance environments. These fake-candidate subprocess tests validate harness rejection paths; they are not Bazel conformance runs.

The runner records expanded Bazel execution-log JSON and counts uncached local Genrule producers for the fixture's declared output identities. A shared diamond must have one producer in a cold run; cache hits are not executions. This scope does not establish exactly-once execution under remote hedging/retries. Generate an independent added-package control with --added-package; it does not mutate the earlier input snapshot.

## Result and measurement meanings

FUNCTIONAL_PASS requires exit 0, exactly one successful completed BEP, expected output digests, absence of forbidden outputs, unchanged source inventory and an unchanged binary. Native BEP validation also requires exactly one non-aborted `expanded` event for the original target-pattern list, exact independently expected expansion membership, and actual successful configured/completed child events. A successful `buildFinished` and `lastMessage` alone are insufficient. The regression recording in `scripts/skywalker/testdata/recorded-pattern-bep.json` preserves the candidate06 aborted-pattern bug and its working feature-off control; older raw evidence remains unchanged and requires reassessment under the stronger oracle. Input snapshots record file contents/modes, directory membership and symlink targets before/after. Generated fixture inputs are controlled snapshots; this comparison does not prove atomic capture against an adversary mutating and restoring files mid-build. General mutable-snapshot coherence is a later gate.

Each run preserves the resolved manifest, binary hashes, the runner module captured and hashed at import, balanced randomized block order, argv, stdout/stderr, BEP, profile, source inventories, host inventory, process samples and cgroup counters. No failed run may be removed from a paired analysis. The summary uses paired-block bootstrap intervals; it applies Bonferroni adjustment across its displayed arm/metric comparisons. All summaries remain DESCRIPTIVE_ONLY until the full measurement prerequisites exist.

Cache-state labels are exact:
- cold_application: new output base, empty repository/action stores for each block/arm.
- warm_resident: preparation then measured build in the same daemon and output base.
- restart_preserved_disk: preparation, owned-daemon shutdown, measured build retaining disk state and materialized outputs.

Preparation is recorded, never disguised as free reuse. This implementation does not yet restore externally prepopulated semantic stores, remove output views for a fresh newcomer, or establish true cold OS cache. OS cache is warm/uncontrolled unless an external controlled-cold procedure and evidence are recorded. Minimal output flags are sent, but a local genrule fixture does not prove remote minimal-download semantics.

The final primary memory gate uses a dedicated build-control cgroup including anonymous, file and kernel charges, with action charges separately partitioned. Unattributable control/action memory is HOLD. PSS is a companion residency diagnostic, never added to cgroup memory. Current PSS samples sum observed process-tree values at the same instant, then take the peak; they include control and actions, and short-lived processes may be missed. Current cgroup counters are a separate whole-scope record. File-backed/mmap residency, page cache, native storage buffers and temporary publication state must not be counted twice. Remote worker CPU, control/action CPU partition, first-demanded-action clocks and semantic/durable-ready timestamps remain explicitly unmeasured here. A cache hit is not an execution-start event.

Performance mode returns HOLD without executing commands if foreign Bazel servers exist, host memory/disk are below guard, binary pins/sample registration are missing, or the current process is not alone in the explicitly configured dedicated cgroup. Idle foreign servers are conservatively treated as contention. It does not obtain cgroup privileges automatically. Functional mode permits a contended host and retains every reason performance remains ineligible.

### Explicit-launch cgroup component

`scripts/skywalker/cgroup_accounting.py` and `cgroup_launch.c` provide a separate Linux component runner. They are not integrated into `benchmark.py` and do not qualify its existing process-polling metrics. The caller supplies an already delegated parent with CPU and memory enabled. The runner creates one unique `skywalker-cg-<nonce>` child containing `control` and `actions` siblings, enables only available controllers inside that new child, and never changes the parent or global controller settings. Cleanup verifies the created directory identities, refuses unexpected subtrees or populated removal, and confines timeout termination to the owned cohort's `cgroup.kill`.

The native launcher uses `clone3(CLONE_INTO_CGROUP)` so the payload starts in its selected leaf and descendants inherit membership. There is no post-launch PID migration fallback. The parent launcher and Python observer are outside the cohort; their resource cost is explicitly excluded from these **component** counters. A controller payload can invoke the launcher to create an action directly in its sibling, keeping that inner launcher's overhead in control. Neither mechanism establishes that every real Bazel action uses this boundary.

Cross-subtree placement also requires permission at the common ancestor. On the current WSL host, an unprivileged observer in `/init.scope` cannot launch into the delegated subtree: the recorded run fails with EACCES before payload execution. The approved component qualification used privileged outer orchestration while restricting mutations to unique descendants of `/sys/fs/cgroup/skywalker-20261114`. The component result does not qualify broader permissions or arbitrary privileged builds. The separate generated-fixture qualification below records its explicitly authorized privileged scope. A future unprivileged protocol must start its observer inside the delegated hierarchy or use a narrowly scoped launcher service.

The standalone command records before/after snapshots and cumulative CPU/PSI deltas for each leaf and the whole cohort. It also retains `memory.current`, lifetime `memory.peak`, `memory.stat`, memory events/swap, limits, controller availability and I/O counters when exposed. Capture timestamps bracket each set of file reads; these are not atomic cross-file or cross-group snapshots. Do not subtract memory peaks, sum sibling peaks, treat an endpoint `memory.stat` breakdown as the breakdown at peak, or add PSS to charged memory. Shared file/page-cache charges follow kernel attribution and still require a matched preconditioning policy. Missing counters are explicit; the present delegated parent has no I/O controller enabled.

The opt-in component tests compile the small launcher with `cc` and test short-lived fork CPU against `RUSAGE_CHILDREN`, direct sibling placement plus grandchild inheritance, and timeout cleanup. Enable them only with an explicitly owned parent:

```sh
SKYWALKER_TEST_CGROUP_PARENT=/path/to/already-delegated-parent \
  python3 -B -m unittest discover -s scripts/skywalker -p test_cgroup_accounting.py -v
```

The recorded November 14 component qualification has seven passing tests under the stated privileged orchestration; the failed unprivileged run is preserved separately. This proves the component launch/accounting contract only. The following qualification adds one real Bazel executor path; it does not promote the general benchmark runner or its economic gates.

### Generated Bazel sandbox qualification

`scripts/skywalker/qualify_bazel_cgroups.py` accepts pinned Bazel and launcher binaries, an already delegated parent, a new run directory on the task disk, and an explicit positive per-action memory limit. It generates its own native genrule fixture and accepts no caller repository or extra build flags. A finite orchestrator starts in `control` through `CLONE_INTO_CGROUP`, then runs the client, inherited daemon and owned-output-base shutdown there with isolated HOME/TMP and ignored rc files. Every logged action must be an uncached successful `linux-sandbox` execution; any fallback fails qualification.

Bazel's existing `linux-sandbox -C` gate places its PID1 bootstrap into an action cgroup before that process can fork the action. The brief bootstrap before the gate remains charged to control. The harness validates the owned server's PID, start identity, output-base argument and control membership, then checks the exact inode of its sibling `blaze_<pid>_spawns.slice`. Each generated action waits at a trusted observer gate, reports `/proc/self/cgroup`, and starts three short-lived helpers that report the same membership. The observer verifies the preregistered memory limit before releasing each gate. An empty harness-owned keeper child preserves aggregate action counters through Bazel cleanup and daemon shutdown; only verified, empty owned groups are removed afterward.

The November 14 run against pinned candidate `7b1a5d77` passed all four action and twelve helper placement oracles with two jobs, a 512 MiB JVM heap and a 256 MiB cap per action. Final cumulative CPU reconciled exactly: 7,676,987 microseconds in control plus 134,285 in actions equalled 7,811,272 in the cohort. The evidence retains the immutable registration, binary/toolchain/source hashes, execution log, outputs, 357 counter/process samples, final memory/PSI records and successful owned-cgroup cleanup. Ten pure oracle tests cover missing evidence, wrong placement/runners, unexpected executions, nonquiescence, OOM and unexplained CPU totals. I/O-controller counters remain unavailable in this delegation.

This is **LOCAL_SANDBOX_ACCOUNTING_FUNCTIONAL_PASS** for that generated fixture only; `measurements_passed` remains false. The observer, outer launcher, gates and keeper are qualification scaffolding, with their exclusions and effects recorded. Sampled process identities diagnose helpers but do not enumerate every short-lived PID. Unknown sampled control helpers remain in the control total. Lifetime aggregate memory peaks must not be summed across roles. Persistent workers, remote execution, other local strategies, arbitrary repositories, general `benchmark.py` integration, instrumentation overhead, matched cache charging and A/A economics remain **HOLD**. All original M0 and later acceptance gates remain unchanged.

## Acceptance and progression

The census reads the owned output base's server/server.pid.txt, validates the live /proc command line against the exact --output_base argument and rechecks the process start time. It seeds detached Bazel servers independently of the client ancestry, then follows their workers. Samples occur before client launch, during execution and after client return. Records include PID/start ticks, parent PID, PID namespace/NSpid, binary SHA256 and output base as instance identity. A detached-server-with-worker test and a mismatched PID-file test exercise those paths. An omitted observed helper row fails the accounting oracle. Missing short-lived observations and missing control/action attribution still prevent economic qualification.

M0 controls are: released 9.3.2; pinned upstream Skymeld; pinned upstream Skymeld+DFS; exact candidate feature off; exact candidate feature on. Current DFS flag is --experimental_skyframe_loading_and_analysis_dfs_scheduling. The experimental target-window flag bounds requested roots; it **does not** certify bounded total graph memory.

Before decision data: freeze cache tuple, source/toolchains, resource caps, mandatory workloads and endpoints. Use a separate pilot, then a fixed confirmation size (proposed 20 blocks; 12–30 chosen before confirmation), balanced randomized paired arms and simultaneous 95% intervals. The runner's default single functional block is not that experiment.

A ceiling passes only if the confidence interval's upper bound meets it; fails if the lower bound exceeds it; otherwise INCONCLUSIVE. Correctness has zero tolerance. Historical final N10 hypotheses remain 50% lower build-control RAM, 30% lower control CPU/completed request and <=10% individual-request latency regression. They do not gate tiny native prototypes. An additional N1 <=10% guard is proposed separately.

M1 requires a causal latch showing demanded execution while unrelated discovery remains incomplete, no unnecessary actions, genuinely bounded admitted owned state and recoverable completion references. M2 adds alias/identity/eviction/crash oracles. M3 requires a real Go/cgo/Datadog closure with 100% supported semantic identity coverage and fully charged costs. Unknown identity is bypass, not reuse. No simulated graph, requested-root window or successful fallback may be reported as those gates passing.

## Resource state at bootstrap

`workload_commands.py` prepares four real-workload build commands against the read-only Git archives. It requires an existing explicit `--binary`, an `--arm` name, `--workloads-root`, an unused `--run-root`, and a new `--output` JSON. It verifies snapshot revision/tree and inventory-file digests and captures the actual binary digest. It never executes a build or assumes a candidate binary exists. Use `--build-flag=--experimental_merged_skyframe_analysis_execution` for an explicit Skymeld arm, add `--build-flag=--experimental_skyframe_loading_and_analysis_dfs_scheduling` for DFS, or `--skywalker` for the candidate arm. Every command includes the common project-config exclusion.

The original cgo replay uses `build //tests/core/cgo:opts_test`: that checks compilation only. SkyWalker now supports native `test` dispatch for positive explicit main-repository labels naming parallel test rules. The nine-case native integration suite covers real runfiles, execution arguments/filter, failure reporting, BEP summaries, early execution before later package discovery, same-server cached/uncached commands, and build-to-test reclassification. Test suites, wildcard/exclusion selection, exclusive scheduling/tags, and loading-time test selection filters remain explicitly rejected. This narrow capability does not establish full test-command compatibility or close M1/M2/M3.

`m3_test_capability.py` separately prepares and inspects actual cgo `opts_test` and runfiles `local_test` commands. Its oracle requires both named Go test cases, uncached native test events and spawns, successful summaries, and exactly one producer for each of three generated headers. Configuration version 1 failed analysis because the pinned runfiles fixture references an implicitly exported source from another repository. Version 2 explicitly supplies `--incompatible_no_implicit_file_export=false` in every compared arm, preserves source bytes and failed evidence, and is a separate matched configuration rather than a default-configuration compatibility pass. Toolchain attestation and the complete M3 identity/cost gates remain separate requirements.

The packaged `2ff10938` checkpoint passes that version 2 workload both with ordinary SkyWalker and with action-payload paging at a zero encoded-residency target. The forced-paging snapshot records 27 publications, 58 restorations, 85 evictions, zero paging failures, 11 unsupported registration attempts and 40 cold compatibility-path observations. The unsupported attempts include tree outputs, special/nonregular metadata, rich data/modules and nonordinary artifacts. These counts do not establish a complete graph identity denominator. Cold compatibility observations are not necessarily physical I/O; zero encoded payload residency is not zero retained graph memory. Candidate/upstream recorded Go commands and SDK inputs match; partial post-run native toolchain capture does not establish immutable sysroot admission.

`m3_normalizer.py`, invoked by `workload_smoke.py`, checks the pinned Datadog normalizer separately. It resolves the requested target's default output closure, binds the executable to its successful uncached GoLink output digest, and runs the registered YAML-to-JSON profile. Exit zero alone is insufficient because the pinned program can print validation errors and still exit zero. The oracle requires exactly `switch.json` with the registered name, description and sysobjectid. Pinned upstream and `2ff10938` both pass, with identical executable and normalized-output bytes. This is one behavior case; the wider Datadog closure, cache/edit/newcomer matrix, full identity coverage and cost qualification remain open.

All replay commands disable every rc file and register required flags explicitly, including the rules_go C++17/prebuilt-protoc settings. They clear remote-cache/execution/BES endpoints. This minimal configuration does not reproduce the historical wide-workload rc configuration; its compatibility remains unvalidated. Effective environment, source inventories, output and behavior oracles, and resource admission must be recorded before executing these prepared commands.

Exact M3 source/target pins are recorded in benchmark-contract.json: upstream rules_go v0.65.0 at fb591bc876354b939ef767887e772c15f679a283 (pure Go hello and cgo opts_test with generated headers), Datadog normalizer at 85ad968bca856fa3d4e07b4d8e11961dabe6866f, and the wider three-binary closure at c20cfc1c158a71fab3be6e53515d1a18cfb0b220. Their original .bazelversion values differ from the SkyWalker 9.3.2 control and must remain recorded. Git tree and MODULE/lockfile blob identities are pinned. Export those commit objects; do not copy the unrelated active Datadog/rules_go working trees. None of these pins claims a new SkyWalker build or compatibility pass.

The host was running unrelated cgo/rules_go work. Ubuntu's root filesystem had only about 235 MiB free; a separate root-owned setup created the task's 32 GiB ext4 runtime at /mnt/skywalker-20261113. M0 performance is therefore HOLD. Small functional controls use Xmx512 MiB and one action job by default. Root owns build capacity and runtime allocation. See the task's work/skywalker_environment.md for read-only inventory and historical fixture paths.
