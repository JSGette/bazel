# SkyWalker integration milestones

These are proposed implementation/acceptance steps based on the completed research, not results or schedule estimates. The recommended starting point is a Bazel-derived integration around a new evaluation/result contract. Runtime phase removal, demand-driven discovery, byte admission and recoverable completion are present in the first executable prototype. Milestones sequence engineering work; they do not become runtime phases.

## Non-negotiable implementation boundaries

- One request coordinator owns a dynamic demand graph from initial selection through publication. Discovery remains a live producer while admitted actions execute. A request ends when root producers are exhausted and demanded work/subscribers settle; it must not require building an in-memory list of all roots first.
- Reuse Bazel package/Starlark/rule semantics. Replace the complete `TargetPatternPhaseValue` → `BuildView.update` orchestration contract for this path. Do not implement streaming by repeatedly invoking the old BuildView independently per batch: that risks repeated initialization, incomplete conflict state, duplicate events and command semantics.
- The new coordinator needs an explicit dynamic-root admission interface or equivalent persistent producer task. Existing evaluator entry points that accept a closed root collection are not assumed to support this unchanged. The coordinator and graph must account for still-open producers during termination detection.
- Adapt SkyFunction-style dependency requests to ready/waiting/completed states. Native rule evaluation, provider dependency evaluation and action execution remain causally ordered when semantics require them, without a global stage switch.
- Bounded admission begins immediately: account for ready nodes, suspended work, edges, waiters, decoded payloads and I/O; reserve child/progress capacity. An unspillable task larger than the budget must expose its required working set or fail explicitly, never silently allocate unbounded memory.
- Persist supported completed results before eviction from the first prototype. Start with the smallest transactional backend that can demonstrate this, then compare packed immutable payloads plus catalog against database alternatives. Do not postpone completed-result correctness until a later storage milestone.
- Each request has a coherent source-view descriptor and separate mutable execution/output namespace, even before live dirty checkouts or a worktree manager are supported. Sharing an immutable CAS is not sharing a mutable working directory.
- An action becomes executable only when demanded, fully defined, input-ready and eligible. Keep action registration separate from demand. Unsupported semantic identities/features must be visible in coverage and tests; bypass is not a performance win.

## M0 — Freeze the contract and a reproducible comparator

**Deliverable.** An architecture decision record, versioned result/key schema, request/subscription state diagram, explicit initial compatibility envelope, and a differential benchmark harness. Pin one released Bazel, the inspected development baseline, and relevant rule/toolchain/source revisions. Record effective Skymeld/DFS activation, not only flags. Define comparison outputs, command exit status, target selection, required events, permitted concurrent event reordering, cache modes and measurement scope.

**Concrete work.** Map entry seams in `TargetPatternPhaseFunction`, `BuildView`, `BuildDriverFunction`, `SkyFunction.Environment`, action execution/conflict registration and output materialization. Inventory the values the first fixture requires and mark which can be encoded, rehydrated and identity-preserved. The report's pinned sources identify these seams; a code survey at the chosen base revision must confirm line numbers before edits.

**Benchmarks.** Establish repeatable vanilla/released, development Skymeld, Skymeld+DFS and same-fork-disabled controls. Fixtures: deep chain, wide roots, shared diamond, no root BUILD, negative pattern, generated input and deliberately unused action. Create a delayed discovery latch fixture for ordering proof. Record startup/preparation through client return; characterize noise before selecting sample counts.

**Exit gate.** Harness detects a deliberate wrong output, duplicated action, missed package addition and uncharged helper process. Controls are reproducible enough to assess subsequent changes. This milestone produces no SkyWalker performance claim.

## M1 — First executable pipeline with lazy discovery and a sliding window

**Deliverable.** A genuine vertical slice in the Bazel-derived executable: recursive root producer → package/rule evaluation → demanded action → completion/publication, all in one scheduler. Support explicit labels and a constrained recursive-pattern set, native `genrule` and `filegroup`, with a platform-appropriate hermetic fixture helper. Input views are preexisting immutable fixture revisions; request attachment and lazy traversal are measured. Live mutable filesystem capture is explicitly outside this initial capability envelope.

**Concrete work.** Introduce the request coordinator/dynamic-root API, replace the eager root-set handshake for the slice, connect supported SkyFunctions through an adapter, and route safe action demand past the old top-level-only `BuildDriver` handoff. Keep request-wide conflict registration and events alive across root batches. Root discovery uses resumable directory cursors, with inclusion/exclusion decided before admission. The scheduler has byte limits and progress reservations on day one. A simple transactional completed-result table holds supported immutable results and their dependency evidence; RAM entries are handles.

**Benchmarks.** Pause discovery with a test latch after the first eligible package. A genuinely requested action must start and complete while undiscovered packages remain. This proves more than Skymeld's overlap between already discovered top-level roots. Verify explicit-label builds do not enumerate unrelated package directories, recursive patterns work without a root BUILD, exclusions do not launch excluded-only actions, and declared-but-unused actions execute zero times. Sweep fixture graph size at a fixed admission budget; force completed payload eviction and then late diamond demand.

**Exit gate.** Correct output/status; no global phase barrier on this supported slice; no undisclosed whole-tree admission scan; no duplicate producer for a supported node within the immutable request; no deadlock under very small windows; late demand rehydrates retained completed results rather than rerunning them. Measure memory instead of equating node counters to bytes. A large atomic package/provider may establish a documented minimum working set.

**Stop/pivot.** If this only invokes ordinary Bazel builds in batches, waits for all roots, or loses correctness when root discovery overlaps actions, it has not met M1. Fix the orchestration boundary before increasing feature scope.

## M2 — Stable values, provider identity and eviction-safe integration

**Deliverable.** Typed immutable result handles and a lifecycle adapter for the chosen native subset and the provider structures needed by the next real-rule slice. Preserve origin/alias identity, nested sets and artifacts. Distinguish computed values, restored values, resident payloads, durable payloads and active pins. Expand supported SkyFunction families deliberately; retain unknown/opaque values only with explicit accounting and a named support limitation.

**Concrete work.** Remove owning parent references where a handle is safe; release pins at last actual use; coalesce concurrent hydration. Record dependency requests once and suspend/restart with explicit accounting. A cached dependency structure is validated before consumers can read it. Ensure computed/restored mixed branches do not duplicate provider/NestedSet identities or action registrations. Reconstructing runtime objects must not automatically reserialize them for publication.

**Benchmarks.** Force eviction between each pair of diamond consumers; mix restored and locally recomputed dependencies; compare outputs/action definitions to Bazel; mutate one dependency and confirm exact invalidation. Kill the process before and after durable completion visibility and restart against the same store, checking that only fully recoverable results are accepted. Test a large fan-in provider, long chains, and many blocked parents under a budget. Count semantic evaluations, hydration calls/bytes, serialized bytes, pinned payloads, peak RSS/heap and storage time separately.

**Exit gate.** No incorrect aliasing, duplicated action registration, linker/package identity error, untracked pin or memory-permit deadlock. No repeated semantic evaluation caused solely by RAM eviction for retained supported results. Document every eager frontend structure that prevents a tighter bound.

**Stop/pivot.** If stable handles require pervasive frontend rewrites, write the measured extraction-vs-clean-frontend decision now. Do not quietly retain the full original graph and call the smaller new registry bounded memory.

## M3 — First real rule ecosystem and workload

**Deliverable.** End-to-end `rules_go` build/test support over pinned immutable input/repository snapshots, then the historical Datadog normalizer and a wider target set. Go is the recommended first real family because prior Skycache work already provides workloads and actual provider/linker failure cases; language preference can change this choice before implementation. Keep the native fixtures as cheap regression gates. Capture real result/dependency access traces for M4's storage comparison; live dirty-source support remains M5.

**Concrete work.** Support the real provider, nested-set, configuration, repository and toolchain closure this family actually needs. Include requested output groups, runfiles/test actions, minimal/toplevel materialization and generated inputs. Bzlmod/repository work enters the same demand machinery; required resolution semantics remain causal prerequisites. Add action-demand propagation only where required outputs can be known safely. Do not replace Go rules with hard-coded commands to manufacture a win.

**Benchmarks.** Cold graph/action cache; cold graph with warm action cache; warm resident no-op; source edit; shared dependency edit; fresh newcomer; explicit target; `//...` with identical explicit exclusions on every comparator. Force restoration/recomputation mixing and late provider reuse. Measure time to first demanded action and total latency separately. Use one large top-level target to characterize remaining semantic limits: earlier leaf execution is an opportunity to demonstrate, not a promise when the parent has not determined demand.

**Exit gate.** Correct outputs, test results, action definitions and output policy against pinned Bazel; substantial supported semantic coverage with no hidden fallback. Benefit must survive integrated accounting. Do not extrapolate native fixtures or high cache-hit counts into a real-workload speedup.

## M4 — Storage economics and crash-safe completed-result publication

**Deliverable.** One stable storage API with two or three interchangeable experimental layouts: simplest transactional database baseline; packed immutable result/certificate chunks plus transactional catalog; only a heavier embedded KV option if representative load justifies it. This is a backend choice behind the M1 contract, not a custom database project.

**Concrete work.** Stable digest references; semantic-key-to-candidate lookup; incremental dependency certificates/graphlets; durable payload before atomic completion visibility; generation fencing; retained-root manifests; active-use pins and streaming GC. Avoid one complete decoded graphlet or huge compressed pack per tiny lookup. Preserve bounded, workload-local batching. Keep transient in-flight ownership distinct from the durable result index.

**Benchmarks.** Replay the same captured result/dependency access trace through all layouts, then repeat integrated M1/M2 builds. Measure append/commit cost, random/clustered reads, warm/cold decoding, newcomer lookup, bytes written/read, index/OS-cache memory, GC/compaction tail latency and disk footprint. Crash before/after blob durability and catalog commit; delete an unpinned blob; kill a writer while readers hold leases.

**Exit gate.** Published completion never refers to unrecoverable required state within the promised retention scope. RAM eviction does not provoke semantic recomputation; durable loss follows explicit retry/recompute/fail policy. Select the simplest backend that meets integrated cost and durability requirements; an isolated storage throughput win cannot outweigh build regression.

## M5 — Coherent live sources and shared work across independent requests

**Deliverable.** A portable source-view abstraction for immutable base revisions plus dirty/untracked overlays and validated observed filesystem reads. Separate output namespaces; an atomic leased in-flight registry with per-request subscriptions. Native worktree discovery/management is deferred. Requests can be submitted against independent directories or immutable view descriptors without inventing a global merged analysis graph.

**Concrete work.** Record file bytes, absence, directory membership, symlink resolution, relevant modes/environment and repo bindings. Detect source mutation during capture/consumption and reject/retry without publishing stale completion. Do not equate Git commit identity or watcher silence with full source identity. Compute semantic candidate matching from relevant dependency evidence; blindly keying every node by whole-workspace snapshot prevents unrelated-edit sharing. Platform adapters must account for case/path/executable/symlink differences. Subscriber cancellation releases only that subscriber; producer fencing prevents stale owners publishing over retries.

**Benchmarks.** Three, then ten independent requests: identical inputs, unrelated edits, a shared header/BUILD edit, newly added package, changed missing-file observation and divergent repository mapping. Fresh newcomer has no own preparatory build. Cancel the first subscriber, kill the producer, and pressure durable GC while another subscriber waits. Run equivalent source-observation fixtures on Linux, macOS and Windows; track unsupported semantics rather than assuming portability.

**Exit gate.** One producer per equivalent cacheable action in failure-free concurrent tests; canceled consumers cannot cancel live siblings; stale producers cannot publish; zero incorrect reuse under source mutation and negative/directory observations. No unconditional whole-tree scan on admission. Snapshot/validation/attachment costs are fully charged. Cross-platform conformance must pass on actual hosts before claiming those platforms.

## M6 — Difficult semantics and query compatibility

**Deliverable.** Expanded differential corpus for target-pattern/test filtering, selects, split/exec transitions, aspects, toolchains, Bzlmod/extensions/repo mappings, discovered inputs, action rewinds, conflicts, cancellation/error behavior and query/cquery/aquery. Add further rule families according to the versioned compatibility envelope.

**Concrete work.** Preserve eager language semantics (`fail`, `print`, glob/macro effects), package boundaries and visibility. Query requests use the same demand/store contracts with different requested results; they can demand broad information without forcing every build to retain it. Add output-conflict reservation/checking, immutable publication, and explicit behavior when a later error arrives after independent execution. Exclusive tests, coverage ordering and command-specific obligations must become dependency/resource constraints rather than a hidden general analysis/execution phase.

**Benchmarks.** Differential correctness/mutation corpus plus performance checks for each newly supported semantic family. Test graph-changing edits, cycles, output collisions, missing remote/local blobs, external-repo configuration changes, non-cacheable actions, and query after RAM eviction. Compare statuses and required diagnostics/events under the declared ordering contract, not arbitrary concurrent timestamps.

**Exit gate.** All newly declared compatibility cases pass across supported platforms. No silent phase fallback, stale dependency consumption or cache bypass concealed as success. Regression in the M1 ordering invariant is a stop condition.

## M7 — Scalable economics and the frontend decision

**Deliverable.** A decision-grade performance report on real and adversarial workloads. Every optimization tested alone and combined where interactions matter. Freeze cache state, memory/resource limits, storage behavior and measurement boundaries across comparators.

**Benchmarks.** Scale graph size, fan-out/fan-in, window bytes and request concurrency independently. Include 1, 3 and 10 requests, cold and warm storage, diverging snapshots, wide providers, slow I/O and cache pressure. Aggregate clients/services/validators, include publication through client return, and report compiler cost separately. Track critical-path latency, CPU, peak RSS/PSS or platform equivalent, OS cache, persistent metadata, storage traffic, hydration/restart work and semantic identity coverage. Check fairness/starvation, not merely aggregate throughput.

**Exit gate.** Adopt explicit performance targets before the final runs. Historical targets are candidates: at least 50% lower aggregate build-control memory and 30% lower CPU per build, with no more than 10% single-request latency regression at ten variants; compare against vanilla as well as the historical fork. Correctness remains mandatory at every size. A statistically inconclusive result is not a pass.

**Decision.** Continue the Bazel-derived frontend when remaining limits can be addressed through localized handles/continuations/orchestration. Choose a new frontend only when measured lifetime/representation constraints require pervasive rewrites and a maintained compatibility corpus is accepted. If storage/validation still costs more than recomputation, narrow the reusable result unit or cache only profitable nodes rather than hiding the cost.

## M8 — Versioned compatibility release gate

**Deliverable.** A distributable SkyWalker with a named Bazel compatibility version, documented commands/flags/rules and a finite release conformance corpus; upgrade/recovery tests and operational retention/resource controls. Partial earlier support is called experimental, not fully compatible.

**Benchmarks.** Clean-room build/test runs of the declared corpus on Linux/macOS/Windows; preserved outputs/cache behavior after restart, storage migration and crashes; representative real projects beyond the initial ecosystem; query/tooling integration; final reproduction of M1 pipeline invariant and M7 economics. Exercise disabled caching, cold rebuilds and unsupported-feature rejection so success does not depend on prior hidden state.

**Exit gate.** All declared semantics and portability requirements pass, benchmarks are reproducible, and compatibility gaps are enumerated. Full Bazel compatibility is a release claim tied to this version/contract—not a conclusion drawn from parsing Starlark or building one repository.

## Dependency and stop rules

The core chain is M0 → M1 → M2 → M3 → M4 → M5 → M6 → M7 → M8. M4 storage selection and M5 live-source/sharing work can run in parallel after M3 supplies real records and a representative semantic closure. Portable source-observation work can start earlier after M1 contracts stabilize. This does not postpone M1's immutable source identity or durable completion. Run earlier ordering/correctness fixtures at every milestone. Do not start broad optimization before M1 proves the requested pipeline; do not broaden result reuse before its identity/eviction correctness passes; do not claim performance based on unsupported bypasses; do not claim production compatibility before M8.

The architecture leaves deliberate freedom in language, catalog backend and pack layout. Those decisions should follow the adapter, semantics and measured cost boundaries rather than drive a premature rewrite.

