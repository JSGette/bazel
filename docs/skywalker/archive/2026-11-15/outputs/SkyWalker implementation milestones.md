# SkyWalker implementation milestones

Build SkyWalker first as a Bazel-derived executable with a new demand scheduler, explicit result lifetimes and replaceable persistent storage. **The first runnable milestone must already have one pipeline, lazy discovery, byte admission and recoverable completed results.** Milestones organize implementation work; they never become runtime loading, analysis or execution phases. This plan extends the [SkyWalker architecture decision](https://chatgpt.com/space/page_c69c228c681881919247086d8ffff81b).

Every threshold below is a **proposed acceptance gate, not an observed result**. M0 freezes the thresholds, mandatory workloads and measurement protocol before candidate comparisons. New workloads require a versioned preregistration before their confirmation runs. No implementation or benchmark has been performed for this plan.

## Milestone map and invariant

- **M0:** freeze compatibility, interfaces, baseline controls and benchmark harness.
- **M1:** run the first integrated lazy pipeline with a reference store.
- **M2:** prove identities, handles, pressure, eviction and recovery.
- **M3:** complete a real Go/Datadog dependency closure and capture real storage traces.
- **M4:** compare packed storage with the transactional reference.
- **M5:** support coherent dirty snapshots and shared N3/N10 requests.
- **M6:** complete the declared semantic and platform compatibility corpus.
- **M7:** qualify integrated memory, CPU and latency economics.
- **M8:** pass sustained churn, recovery and release gates.

```mermaid
flowchart LR
  M0[M0 Contract and harness] --> M1[M1 Integrated pipeline]
  M1 --> M2[M2 Identity and lifetimes]
  M2 --> M3[M3 Real Go closure]
  M3 --> M4[M4 Storage contest]
  M3 --> M5[M5 Snapshots and sharing]
  M4 --> M6[M6 Compatibility corpus]
  M5 --> M6
  M6 --> M7[M7 Economic qualification]
  M7 --> M8[M8 Soak and release]
```

This diagram shows implementation dependencies. M4 and M5 can proceed in parallel after M3. Differential compatibility tests accumulate from M1; M6 closes their declared coverage. A native worktree manager, multi-host scheduling and a custom database are deferred. Coherent input views, separate output namespaces and cancellation ownership are present from the beginning.

The invariant is: discover only demanded work, execute eligible actions without a global barrier, and retain valid completed results without retaining every decoded object. A task can still have causal prerequisites or a minimum working set. Arbitrary BUILD/.bzl evaluation cannot skip required statements, and an action cannot run before its demanded outputs are known. [BUILD semantics](https://bazel.build/concepts/build-files), [requested outputs](https://bazel.build/extending/rules#default-outputs).

## One benchmark contract applies throughout

**Controls.** Pin a released compatibility target, current development snapshot `86c127470f4b0ab25a066788d8436e5cde1e9a0d` with Skymeld, that same snapshot with DFS scheduling, the exact candidate fork with SkyWalker disabled, and SkyWalker enabled. Verify effective feature activation. Current source already offers overlap and DFS; overlap between already discovered roots alone is insufficient evidence of SkyWalker's new pipeline. Compare conformance against the reference matching the semantic base; cross-version performance comparisons use a declared common feature set. [Pinned Bazel options](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/buildtool/BuildRequestOptions.java).

Record code/rules/toolchain hashes, source manifests, flags, environment, OS/filesystem, hardware, CPU policy, memory/storage limits, seeds and endpoint versions. Give each N-request cohort the same **total** CPU, memory and executor capacity. Conventional concurrent builds use separate output bases/input views but the same cache topology and backend deduplication policy as SkyWalker. Existing REAPI merging stays enabled equally. Source capture, newcomer attachment and publication are charged; a newcomer cannot run its own preparatory build.

**Cache states.** Record daemon residency, semantic store, repository/download cache, action cache, output CAS, materialized outputs and OS cache independently. Mandatory states are application-cold, restart reuse, resident no-op, source/configuration edits and cache-pressure reuse. Minimal output is mandatory; toplevel/all are separate cohorts. Restore identical disposable cache populations or isolated namespaces for each arm so treatment cannot warm control. Cache seeding is reported separately and in amortized lifecycle cost. A new daemon or `bazel clean` does not establish OS-cold state. Use isolated reset facilities when available; otherwise label OS cache warm/uncontrolled. Never flush global user caches for these tests.

**Repetition and decisions.** Use six pilot blocks, then freeze a confirmation count: 20 randomized balanced paired blocks by default, with a preselected range of 12–30 based on pilot noise. Restore starting state per block. Report all runs, paired ratios, medians and 95% confidence intervals from resampling independent blocks; final mandatory comparisons use simultaneous intervals or a stated familywise procedure. A maximum ratio passes only when its upper interval bound meets the limit, fails when its lower bound exceeds it, and otherwise is **HOLD / inconclusive**. Do not extend sampling until a desired result appears. Build p99 is not credible from these sample sizes; storage-operation percentiles use sufficiently large operation traces and still report run-level variation.

**Accounting.** Measure invocation start, source-view readiness, established action demand, cache resolution, dispatch, actual worker execution, result availability, client return, durable completion and maintenance quiescence. Cache-hit satisfaction is distinct from execution; all-hit requests have execution-start latency marked N/A. Remote dispatch and worker start use separate clocks with stated uncertainty. Build-control CPU includes clients, evaluators, storage, validation, capture and publication helpers. Action/compiler/test CPU, including remote work, is reported separately and in total CPU. Unmeasured shared-service CPU prevents a total-CPU claim.

Primary aggregate control-memory qualification uses a **dedicated Linux control cgroup's peak anonymous + file + kernel memory**, with action processes in a separate sibling subtree. Freeze shared-page/cache attribution and preconditioning at M0, identically across arms. Record synchronized control-process PSS as a companion, plus action and whole-cohort peaks; sum processes at each instant before taking a PSS peak. Include database caches, mapped resident pages, buffers, pins, waiters and pending publication. **Do not add PSS to cgroup memory or count mapped pages again.** If comparable control-cache attribution cannot be established, report process-PSS results but mark the aggregate-memory gate HOLD. Report reclaim, faults, swap and I/O pressure. Windows commit and macOS footprint remain distinct platform metrics. Cross-platform correctness is mandatory; quantitative claims elsewhere require validated measurement equivalents.

Every run produces `results.json`, trace, exact replay command, immutable run manifest, content/action/outcome diff, memory-ownership accounting and identity-coverage ledger. Record semantic evaluations, rehydrations, validation work, prefix restarts, producer counts, bypasses, bytes, disk allocation and maintenance. For each milestone's supported corpus, identity/observation coverage is **100%, with zero silent fallback**. Unsupported work elsewhere stays visible and charged. Synthetic fixtures generate their graphs lazily, so the harness does not hold the graph being “saved.”

## M0 Freeze contracts and validate the harness

**Implement.** Write the compatibility envelope and schemas for semantic keys, result/certificate handles, request subscriptions, source views, retention and publication. Choose the host-language/FFI boundary for minimum integration risk; use the existing runtime initially unless a measured seam justifies another language. A historical Rust preference does not override this decision. Pin the released semantic target and all comparator revisions.

Map the actual integration seams in target discovery, `BuildView`, `BuildDriver`, dependency requests, conflicts, execution and materialization. Specify a dynamic-root API and termination detection that accounts for still-open discovery producers. Do not assume a frontend library already exists. Current `BuildView` consumes a completed target-pattern result, and `BuildDriver` waits for configured targets; those contracts require explicit adaptation. [BuildView](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/analysis/BuildView.java#L223), [BuildDriver](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/skyframe/BuildDriverFunction.java#L150).

**Benchmark.** Run A/A controls and all applicable baseline arms on native chain, diamond, wide-root, missing-root-BUILD, exclusion, generated-input and unused-action fixtures. Add deliberate oracle faults: wrong output, duplicate action, missed package addition and omitted helper-process accounting. Prepare the discovery latch used in M1. Identify the real Go workload revisions and mandatory final cohort classes now.

**Exit gates.** All four injected faults are detected; deterministic fixtures reproduce; every required process and lifecycle endpoint is accounted for. The upper confidence bound of coarse instrumentation wall/CPU overhead is at most **1.05**, or decision runs use an independently validated lower-overhead path. Fixed confirmation samples must resolve the chosen performance thresholds; unresolved attribution/noise holds the affected economic claims.

**On failure.** Repair the harness or narrow the measurable claim before evaluating candidate performance. M0 makes no speedup claim and does not implement the new runtime.

## M1 Run the first genuine unified pipeline

**Implement.** Connect a live recursive root producer to package/rule evaluation, demanded actions and completion in one Bazel-derived executable. Support explicit labels, a declared recursive/exclusion subset, native `genrule`/`filegroup`, and a small hermetic test rule using a portable fixture helper. Input fixtures are preexisting immutable revisions, with separate output views. Replace the eager root-set handshake for this path; repeatedly invoking ordinary Bazel builds for batches does not qualify.

Include one live promise per supported computation, depth-biased ready scheduling, resumable dependency waiting, request-wide conflicts/events, and byte admission from the first build. The budget includes queues, continuations, edges, decoded values, I/O and publication, with a reserved portion for progress. Use SQLite immutable records and a small completion catalog as the reference implementation; this is a backend choice to test, not a permanent database requirement.

Semantic readiness can wake pinned live consumers immediately. Bounded group commit subsequently establishes durable reuse. The last live copy cannot become evictable until its required closure is recoverable. These are per-result states, not global phases; avoid per-edge fsync-before-wake. SQLite's concurrent-reader/single-writer WAL model requires short transactions and managed checkpoints. [SQLite WAL](https://www.sqlite.org/wal.html).

**Benchmark.** Use 64, 1,024 and 16,384 targets, explicit and recursive selection, no root BUILD, exclusions, diamonds and unused registered actions. Hold unrelated recursive discovery behind a test latch after one eligible package is found. A genuinely demanded cache-miss action must **start and finish before latch release**. Run unlatching production-style versions for performance measurements. Sweep proposed fixture budgets of 8/32/128 MiB, force payload eviction, then request a late dependency consumer.

**Exit gates.** Zero wrong outputs/statuses or unused action executions; 100% supported identity coverage; zero unrelated directory enumeration for the explicit-label fixture; one producer per supported identity; no permit deadlock; retained late results rehydrate without reevaluation. All owned dynamic allocations fit the declared budget, including reserve. A supported oversized value must split/spill compatibly or fail with an explicit required-working-set error; no unbudgeted oversize exception is allowed. Report fixed runtime/interpreter footprint separately, without relabeling growing frontend allocations as fixed. This does not promise strict arbitrary-Starlark RSS enforcement. Repeat the ordering oracle across **100 seeded discovery orders** with zero failures.

**On failure.** Redesign orchestration before adding rules. A parent whose output demand is still unknown, or one giant atomic package, remains a stated causal/working-set limitation. Overlap only after all roots are discovered fails M1.

## M2 Prove identities and lifetime control under pressure

**Implement.** Introduce typed handles and audited provider, artifact and NestedSet identity/alias preservation. Replace parent ownership with handles where safe, coalesce hydration, validate cached dependency structure before consumption, and distinguish computation from reconstruction. Unknown opaque values remain explicitly pinned/accounted until their contract is supported. Add retention roots, integrity checks, crash recovery and visible missing/damaged-result handling.

**Benchmark.** Mix restored and recomputed diamond branches, evict between consumers, mutate one dependency, and test absent files becoming present, directory changes and configuration differences. Exercise deep chains, fanout 64–4,096, late reuse, genuine cycles, many blocked parents and a value larger than the window. Use **10,000 seeded graph/request orders**. Compare identical-shape 1×/4×/16× work at fixed frontier, depth, maximum value, concurrency and budget; test other depth/value growth separately.

Inject every deterministic publication transition plus **1,000 seeded operation/crash schedules**: partial write, flush, catalog commit, pin change and recovery. Process-kill tests establish process-crash behavior only; power-loss durability requires an appropriate failure model/test facility. Compare with the SQLite reference and feature-off Bazel on applicable semantic fixtures.

**Exit gates.** Zero stale results, illegal aliases, duplicate registrations, false cycles or durable dangling references. Zero semantic reevaluations caused solely by RAM eviction while valid results remain retained. Tracked bytes never exceed the budget; the oversized fixture must split/spill within it or return the declared error. The upper interval bound for charged control-memory plateau growth from 4× to 16× is **≤1.10** on fixed-shape bounded fixtures. Disk growth is recorded. Every continuing fixture finishes within its preregistered timeout; no deadlock or untracked pin survives.

Uncommitted work may repeat after a crash. Missing backing produces verified recovery, permitted recomputation or an explicit error—never a false hit. Require one valid fenced publication, not impossible exactly-once external effects.

**On failure.** Fix ownership/identity before broader reuse. If decoded frontend references force graph-sized retention, document the measured representation obstruction instead of declaring only the new registry bounded.

## M3 Complete a real Go and Datadog closure

**Implement.** Support an actual pinned `rules_go`/cgo fixture, Datadog normalizer and a wider multi-binary closure over immutable input/repository snapshots. Carry the real Bzlmod/repository, configuration, toolchain, provider, nested-set, generated-input, test/runfile and output-group dependencies required by this slice. Do not substitute hard-coded compiler commands for rule evaluation. Edits in this milestone create new immutable snapshots; live dirty capture arrives in M5.

Capture actual serialized record sizes, dependency groups, reuse distances, access order, hydration, validation and publication costs for the storage contest. Instrumentation support must cover the chosen closure. The earlier experiment's tiny supported-identity fraction cannot become another trace-only milestone. [Earlier inconclusive gate](https://github.com/JSGette/bazel/blob/jsgette/shared-evaluation-gates-20261107/docs/jsgette/measurements/shared-evaluation-2026-11-07/m1-gate-assessment.md).

**Benchmark.** Against all applicable controls, run application-cold, cold graph/warm action cache, restart reuse, resident no-op, source edit, shared-dependency edit and fresh newcomer. Use explicit targets and recursive selection with identical exclusions. Measure minimal and toplevel outputs separately. Force mixed restore/recompute paths and late provider reuse. Include a single large top-level target; earlier leaf execution counts only when demand is already established. Re-measure workload size rather than importing historical node counts.

**Exit gates.** **100% identity/observation coverage** for the declared closure, zero hidden fallback, and exact required output/test/status/action semantics. Minimal mode materializes zero unnecessary output bytes. A fresh request reuses retained work without its own preparatory build. All primary cost rows and real storage traces are reproducible under the common protocol, including publication and attachment costs.

**On failure.** Unsupported closure or wrong provider identity blocks expansion. A confirmed cost regression is recorded, and broadening rules pauses for an identified storage/lifetime fix; M4 can test that specific hypothesis. Correctness establishes capability, not a performance win. Cache-hit counts alone never pass an economic gate.

## M4 Select storage using real records and equal guarantees

**Implement.** Keep one typed interface for candidate lookup, immutable chunk reads/writes, atomic completed publication, pins and recovery. Compare SQLite records directly, a one-file-per-object diagnostic baseline, and packed immutable payloads plus a compact transactional index. Stable digests identify objects; segment generation/offset is replaceable physical location. Initially keep SQLite metadata if it avoids inventing index transactions. Add RocksDB only if measured write/batch-lookup pressure survives simpler batching; count its caches and compaction. [RocksDB memory](https://github.com/meta/rocksdb/wiki/Memory-usage-in-RocksDB).

Buildbarn demonstrates packed file/device storage, but its lossy index and rotating cache policy cannot be the authoritative ledger for retained completed work. Preserve result/certificate/output closure with retention roots, integrity checks and ordered payload/index publication. [Buildbarn configuration](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/blobstore/blobstore.proto), [lossy-map contract](https://github.com/buildbarn/bb-storage/blob/8d2acac49b3b17bad8dade297ef98847685d3699/pkg/proto/configuration/lossymap/lossymap.proto).

**Benchmark.** Replay M3's actual traces, then rerun integrated native and Go workloads. Compare identical memory/storage quotas, compression, retention, group-commit and durability semantics. Include warm/cold random reads, concurrent publication, late reuse, long readers, old-block refresh, capacity pressure, disk-full, corruption and crashes. Force at least **two complete rotation/compaction cycles**. Count index/mapped residency, refill, write amplification, WAL, temporary space, recovery and start-to-quiescence maintenance.

**Exit gates.** Every contender first passes M2's zero-error fault/retention oracle. Promote packing only with a confirmed improvement in a preregistered limiting metric: **≥10% integrated latency, ≥15% control CPU, or ≥20% storage footprint/maintenance I/O**, while every mandatory latency guard has an upper ratio bound **≤1.05** and memory remains within budget. A lookup microbenchmark win is insufficient. At fixed dirty-tail/manifest size, normal recovery must not enumerate all payloads; proposed 4×→16× retained-store restart ratio is **≤1.20**. Exceptional repair scans are separate.

**On failure.** Keep SQLite as the reference/default. A provisional small-record winner is not promoted without real Go traces and integrated confirmation. Reject wins obtained by weaker durability, discarded retained results or uncharged background work.

## M5 Add coherent live sources and shared requests

**Implement.** Extend source views to immutable bases plus dirty/untracked overlays and coherent validated reads. Capture contents, directory membership, absence, symlink resolution, relevant modes/environment and repository bindings. Detect concurrent source mutation and retry/reject before stale publication. Git identity or watcher silence is insufficient; avoid unconditional whole-tree admission scans.

Expand the local shared producer registry to independent requests with subscriber-specific cancellation and output views. Keep same-daemon coordination cheap; add leases/fencing only where ownership survives connections or moves across processes. A worktree manager and distributed scheduler are unnecessary. Buildbarn's separate operations sharing a task is a useful ownership model. [Buildbarn scheduler](https://github.com/buildbarn/bb-remote-execution/blob/f22e022dfa042a91c6cd4b57efd537d2fbb75ffb/pkg/scheduler/in_memory_build_queue.go).

**Benchmark.** Run N1, N3 and N10 with synchronized/staggered arrivals: identical snapshots, unrelated edits, shared-header/BUILD edits, new packages, absent-file changes, configuration/toolchain/repository differences and deliberately low overlap. Include newcomers with no own priming build. Cancel first/all subscribers, kill a producer, race stale publication, pressure GC, and mutate sources during capture. Use equivalent snapshot fixtures on Linux/macOS/Windows; port conformance is closed at M6.

**Exit gates.** For healthy overlapping cacheable identities, **exactly one active producer**; distinct identities produce the oracle's distinct count. Zero cross-snapshot reuse errors, output interference or cancellation of needed sibling work. Every mutation is observed coherently or detected/retried. No full-tree admission scan appears in traced reads. For finite bounded fixtures, each continuing request finishes within **10× matched solo service time × ceil(N / effective concurrent slots)**. Freeze the slot count and timeout formula before the run; no post-hoc relaxation. Record queue age and completion order. Non-cacheable work follows its specified scope.

**On failure.** Stop sharing the affected identity family, retain explicit bypass accounting, and repair its proof/ownership contract. Disabling sharing can keep experimental use safe but does not pass this milestone's supported corpus. Charge capture and validation even when they erase a deduplication gain.

## M6 Complete the stated compatibility envelope

**Implement.** Close the versioned corpus for native/Starlark rules, selects and transitions, aspects/providers, Bzlmod/extensions/repository mappings, toolchains, tests/runfiles, output groups/layouts, query/cquery/aquery, generated/discovered inputs, rewinds, conflicts and error/cancellation behavior. Preserve required BUILD/.bzl evaluation and diagnostics. Express exclusive tests and command-specific ordering as dependencies/resources rather than adding a general phase switch. Queries can demand broad graph information without forcing every ordinary build to retain it. [cquery](https://bazel.build/query/cquery), [aquery](https://bazel.build/query/aquery).

**Benchmark.** Run positive, negative, mutation, cold, restart and eviction variants for every claimed feature on actual Linux, macOS and Windows hosts. Include graph-changing edits, missing CAS blobs, output collisions, cycles, non-cacheable actions and query after payload eviction. Run the platform-applicable upstream Bazel correctness suites alongside repository fixtures, representative Bazel self-build/test targets and another real rule ecosystem. Record every skipped/unrun suite and reason. Compare required events/status/artifacts under the declared event-order contract, not arbitrary concurrent timestamps.

**Exit gates.** **100% of the declared compatibility cases pass on all three platforms**, with zero unsupported observations inside that envelope. Applicable execution paths rerun M1's ordering oracle; query/no-action paths explicitly mark that oracle N/A while still passing lazy-traversal and lifetime checks. No silent global-barrier fallback is permitted. Platform memory telemetry must expose transfers into helpers/mappings even where metrics differ. Untested features remain explicitly unsupported.

**On failure.** Hold the affected release scope. A finite passing subset can ship as experimental support, but known feature gaps or relevant unrun suites block an unqualified “fully Bazel-compatible” label and completion of that objective. Preserve the exact pinned-version contract; future Bazel versions need renewed conformance rather than an open-ended promise.

## M7 Qualify the integrated economics and frontend boundary

**Implement.** Freeze the candidate and optimize only measured bottlenecks, testing changes independently and combined where interactions matter. Publish every result, including failed workloads, unsupported cases and maintenance costs. Use all applicable controls and a predeclared rule for selecting the strongest conventional baseline; also disclose feature-off/feature-on differences.

**Benchmark.** Run the preregistered real-workload/cache matrix at N1/N3/N10 with fixed total resources, minimal output mandatory, other modes separate. Include identical and representative divergent high-overlap snapshots, deliberately low-overlap divergence, pressure, slow storage, wide providers and no-op builds. Keep correctness/fault stress separate from successful-throughput cohorts so every performance arm completes the same number of requests. Measure preparation through durable completion and maintenance quiescence, plus user-visible return latency.

**Exit gates.** For each mandatory high-overlap and representative divergent-sharing N10 workload, require peak **control-cgroup anonymous + file + kernel memory** upper ratio **≤0.50** and control-CPU per completed request **≤0.70**. Require individual latency upper ratio **≤1.10 for each mandatory N10 request class**. Add a separate proposed **N1 latency upper ratio ≤1.10**. These preserve the earlier 50%/30% goals and historical N10 latency guard while protecting single-request use. [Historical gate plan](https://github.com/JSGette/bazel/blob/jsgette/shared-evaluation-gates-20261107/docs/jsgette/plans/shared-evaluation-gates-2026-11-07.md).

Deliberately low-overlap cohorts have no 50%/30% savings requirement; their proposed control-memory, control-CPU and per-request latency ceilings are each **1.10**. All limits apply per mandatory workload/resource/class, not an average that conceals regression. Process-PSS savings alone cannot pass the memory gate; unresolved control-cache attribution means HOLD. Whole-cohort/action peaks and pressure telemetry must corroborate the accounting, with no omitted helper/cache costs. Confidence intervals crossing a threshold mean HOLD, not PASS. No correctness failure is tolerated.

**On failure.** Run one bounded, documented bottleneck-fix cycle defined before retest; then narrow the product claim or redesign the limiting boundary. Keep the Bazel-derived frontend when localized handles/continuations/orchestration suffice. Consider a fresh frontend only when measured semantic representation/lifetime constraints require pervasive rewrites and the team accepts the maintained differential conformance burden. Slow storage alone is not evidence for rewriting Bazel semantics.

## M8 Sustain the guarantees and release only the tested contract

**Implement.** Package a versioned experimental/release artifact with migration, rollback, retention, resource limits and diagnostics. Preserve incompatible schema/semantics namespaces. Record supported commands/rules/platforms and explicit exclusions. A release's durability promise names process-crash and power-loss behavior separately.

**Benchmark.** On each claimed platform, run at least **1,000 edit/request cycles** with bounded retained data and enough activity for **three complete storage rotations/checkpoints**. Mix arrivals, cancellation, source changes, retention expiry, disk pressure, crashes and schema upgrades. Replay every minimized earlier failure. Repeat the M1 ordering proof, required M6 conformance and representative M7 qualification on the packaged binary. Exercise empty caches and disabled reuse so hidden priming cannot mask defects.

**Exit gates.** Zero semantic/integrity/cancellation failures, orphan retention pins or stuck producers. After warmup and retention reaches steady state, final-quarter charged memory and allocated-disk peaks stay **≤1.10** of first steady-state-quarter peaks, within configured quotas/reserves. No sustained positive growth trend or unbounded WAL/backlog is accepted. Temporary GC space fits its declared reserve, and recovery remains inside the M4 budget. Packaged-binary performance stays within **5%** of the qualified build on the repeatable primary cells.

**On failure.** Hold release and repair lifecycle/recovery defects. Soak success cannot substitute for missing conformance or M7 economics. Publish only the compatibility, platform, retention and performance envelope actually demonstrated.
