# Bazel and Skyframe architecture for SkyWalker

## Which implementation path is more promising?

### Takeaway

**Recommendation (engineering judgment): choose the replacement-system direction, implemented initially as a Bazel-derived engine that retains Bazel's frontend and rule semantics.** A literal evaluator drop-in cannot meet the requested behavior because some barriers are encoded above the evaluator. A clean-room fully compatible rewrite is possible as a long-term ambition but creates a much larger compatibility project before proving the scheduling hypothesis. The fork is an implementation strategy for the replacement-system option, not a claim that a third choice evades the user's decision.

### Cited Findings

- Baseline inspected: public Bazel master commit `86c127470f4b0ab25a066788d8436e5cde1e9a0d`, whose commit timestamp is 2026-11-13. This is a development snapshot, **not a released-version claim**. [Commit](https://github.com/bazelbuild/bazel/commit/86c127470f4b0ab25a066788d8436e5cde1e9a0d)
- Current `BuildRequestOptions` defaults `experimental_merged_skyframe_analysis_execution` to true and overlap percentage to 100. It also contains `experimental_skyframe_loading_and_analysis_dfs_scheduling`, false by default, which prioritizes resumed nodes and then deeper unstarted nodes to narrow the active wave. These options are experimental/undocumented and command-specific code can disable Skymeld. [Pinned options source](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/buildtool/BuildRequestOptions.java)
- `BuildView.update` receives a completed `TargetPatternPhaseValue`, builds a complete label-to-target map, and then requests analysis/analysis-and-execution. Thus target-pattern discovery is not already a streaming root producer feeding the whole requested pipeline. [Pinned BuildView](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/analysis/BuildView.java#L223)
- `BuildDriverFunction.compute` awaits the top-level configured target or aspect value, checks action conflicts, checks compatibility, and only afterward requests completion/execution nodes. Skymeld therefore overlaps top-level entities; it does not make every discovered leaf action immediately executable. [Pinned BuildDriverFunction](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/skyframe/BuildDriverFunction.java#L150)
- Skyframe already evaluates from requested root keys, discovers dependencies as SkyFunctions run, and supports requests in multiple passes. The graph records dependencies for incremental correctness; implementations must not hide input reads from the engine. [Skyframe documentation](https://bazel.build/reference/skyframe)

### Inferences

- Do not position SkyWalker as adding laziness to an entirely eager Skyframe. The novelty to prove is **streamed root discovery, earlier safely demanded execution, bounded live state, persistent completed values, and reuse across independent requests**.
- Replacing only queue ordering, `ParallelEvaluator`, or graph storage leaves BuildView's complete-target-set contract and BuildDriver's top-level analysis dependencies intact. Reaching the user's outcome needs changes to target discovery, orchestration, action-demand propagation, lifecycle/eviction and possibly value representation, beyond an evaluator swap.
- A Bazel-derived frontend preserves more of the compatibility surface while the kernel is proven. Keep narrow adapters at semantic boundaries, but do not pretend the present frontend is already a standalone stable library.
- A clean-room Starlark parser plus REAPI client is far from full Bazel compatibility. Preserve package/repository identity, visibility, selects, configurations, transitions, toolchains, aspects/providers, native rules/builtins, tests/runfiles, output groups, diagnostics, query tooling and output layouts. Define an explicit versioned compatibility target; "all past and future Bazel behavior" is not a testable promise.

### Gaps

- No execution benchmark was performed in this research. No speedup, peak-memory reduction, or implementation duration is established.
- The current development flags were source-inspected, not run on the user's workloads; default true is not proof of universal Skymeld activation.
- The feasibility and cost of extracting Bazel's frontend behind a stable interface remains a prototype question.

## Can one pipeline remain both lazy and Bazel-compatible?

### Takeaway

Interpret "no phases" as **no global orchestration barriers**: all kinds of work share one demand-driven scheduler. There remain semantic dependencies and atomic completion boundaries. Universal immediate execution and universal avoidance of all large intermediate values cannot be guaranteed for arbitrary existing Bazel rules.

### Cited Findings

- Rule implementations consume dependency providers and register actions; registration alone does not mean an action runs. Actions outside the requested-output graph are pruned. Thus early execution of every registered action would violate demand-only behavior. [Rules and default outputs](https://bazel.build/extending/rules#default-outputs)
- `TargetPatternPhaseFunction` resolves patterns, merges their sets in order, handles negative patterns, and applies target/test filters and test-suite expansion. Streaming discovery must preserve these semantics rather than treating every first-seen match as a final requested root. [Pinned pattern function](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/skyframe/TargetPatternPhaseFunction.java#L76)
- `//:all` selects the root package's rules; `//...` selects packages recursively. A root BUILD file is not a manifest of all other BUILD files, and recursive patterns exclude external repositories. Pattern exclusions do not exclude dependencies needed by remaining roots. [Bazel target-pattern guide](https://docs.bazel.build/versions/main/guide.html#specifying-targets-to-build)
- Bzlmod discovers the transitive module metadata graph before version selection; extensions can consume tags from the resolved graph. Extensions and external repository fetching themselves are lazy when needed. These are different graphs and granularities of laziness. [Bazel modules](https://bazel.build/external/module), [module extensions](https://bazel.build/external/extension), [external dependencies](https://bazel.build/external/overview)
- Incremental conflict detection registers analyzed actions, retains an action graph/output-path trie, and checks later arrivals against prior actions. Its comments explicitly discuss the correctness difficulty of allowing top-level execution amid overlapping conflict checks. [Pinned IncrementalArtifactConflictFinder](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/skyframe/IncrementalArtifactConflictFinder.java#L63)
- `ActionExecutionFunction` handles inputs discovered before/during execution, repeated Skyframe evaluations, sharing with in-flight actions, and rewinding actions after lost inputs. Completion is not universally an irreversible one-time event. [Pinned ActionExecutionFunction](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/lib/skyframe/ActionExecutionFunction.java#L110)
- BUILD files are imperative programs evaluated as sequential statements; order can matter, and the final package declarations are determined when evaluation completes. Each BUILD/.bzl file has an execution context whose values freeze after completion. Symbolic macros are expressly designed for future lazy evaluation, which does not imply arbitrary legacy macros/top-level statements can safely be skipped. [BUILD semantics](https://bazel.build/concepts/build-files), [Starlark contexts](https://bazel.build/rules/language#mutability), [symbolic macros](https://bazel.build/extending/macros)

### Inferences

- For an explicit target, begin directly at its package and dependency demand; still execute required BUILD/.bzl semantics, repository mappings, configuration selection, toolchain resolution and provider dependencies.
- For `//...`, stream a directory/package discovery frontier from the repository root, optionally processing its BUILD first **if present**. A workspace may have no root BUILD. Do not use root-BUILD dependency traversal as a substitute for discovering unrelated packages. Directory-listing/membership dependencies must be recorded so newly added packages are visible next time.
- Parse the full command's pattern/filter semantics first (small command metadata); admit a discovered label only once its inclusion is decidable. Preserve negative patterns, manual tags, test suites and repository boundaries. Some expensive selection commands may need their own on-disk index or materialization.
- Execute when an action is **demanded**, its definition and input identities are known, its generated inputs are ready, applicable conflict/compatibility constraints are met, and resources are available. Anything earlier is speculation, which can do unneeded work. In particular, a parent rule may choose only some dependency outputs after reading their providers; without a lazy/suspendable compatible rule interface, the engine cannot know the required output set earlier.
- One pipeline may issue repository I/O, package evaluation, rule evaluation, CAS lookups and execution concurrently for independent branches. It cannot bypass version resolution that determines a requested repository's meaning or run a consumer before its generator completes.
- Pipeline error semantics need an explicit contract: an unrelated analysis error or late output conflict can be discovered after another action has run. Keep artifacts isolated/content-addressed, preserve final failure status, and prevent conflicting output publication. Requiring that *no action ever runs before any future analysis error* recreates a global barrier.
- "Laziness always" should mean only demanded work and no avoidable whole-graph residency. Arbitrary BUILD/Starlark code can create a huge list or provider, flatten a depset, or require a broad dependency set. Bounded scheduler admission alone cannot bound the memory of one such evaluation. The system needs spillable/lazy values and continuations where semantics allow, or a documented minimum working set per task.
- Distinguish lazy *decoding/loading of already valid persisted values* from lazy *execution of source-language statements*. Skipping an unrelated-looking top-level statement can suppress a `fail`, `print`, `glob` dependency or macro effect and alter Bazel behavior. A demanded package/module may therefore require full top-level evaluation. Preserve those semantics until a verified compatible optimization or expressly versioned semantic extension exists. Even with sliding windows, one package/interpreter state or high-fan-in provider can establish a minimum live working set unless that state is spillable.

### Gaps

- Whether lower-than-top-level action demand can be propagated without executing unused actions needs a concrete prototype with representative real rules. Do not promise that Skymeld's per-top-level wait can disappear in every case.
- Full behavioral parity of error ordering and side effects across all flags is not established. Acceptance should compare required diagnostics/status/artifacts, with explicitly chosen ordering guarantees.

## What traversal, lifetime, cache and verification design follows?

### Takeaway

Use an online demand DAG with single-flight nodes, resumable computation, depth-biased exploration, dependency-ready scheduling and byte-based admission. Keep small completion **records pointing to recoverable results and validity evidence**, not a bare visited set. Sharing caches can avoid a shared multi-worktree evaluator while still supporting independent concurrent requests.

### Cited Findings

- Current evaluator invariants include ready/waiting/done states, at most one queued occurrence per node, in-flight cleanup on interrupts, and versions. Its DFS implementation snapshots priority at task creation and distinguishes in-progress nodes from depth-ordered unstarted nodes. [Pinned AbstractParallelEvaluator](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/skyframe/AbstractParallelEvaluator.java#L72)
- The existing visitor wraps scheduling priority and depth through tasks; changing queue policy is an incremental avenue, but not a complete memory-management mechanism. [Pinned NodeEntryVisitor](https://github.com/bazelbuild/bazel/blob/86c127470f4b0ab25a066788d8436e5cde1e9a0d/src/main/java/com/google/devtools/build/skyframe/NodeEntryVisitor.java)
- Skyframe supports bottom-up invalidation and describes top-down checking as advantageous when only a small portion of a previous large graph is requested. Correct reuse requires knowing input dependencies. [Skyframe incrementality](https://bazel.build/reference/skyframe#incrementality)
- Remote caching separates action-result metadata from a content-addressed output store. A cache hit need not mean that every output is already materialized locally. [Remote caching](https://bazel.build/remote/caching)
- The `ActionKey` shown by `aquery` is not a complete input-content identity: input bytes changing need not change this key. Do not use it alone as a shared completed-action key. [aquery ActionKey FAQ](https://bazel.build/query/aquery#the-actionkey-remains-the-same-even-though-the-content-of-an-input-file-changed)
- `query` describes the loading graph, while `cquery` incorporates configurations/select choices; `aquery` exposes actions/artifacts after analysis. Compatibility requires preserving enough metadata or being able to recompute/rehydrate it. [cquery](https://bazel.build/query/cquery), [aquery](https://bazel.build/query/aquery)

### Inferences

Proposed kernel, not existing functionality:

1. A request captures an immutable input view or a generation with validated reads. Stream roots into a demand registry; atomically attach to an existing in-flight node or create one. Use separate identities for semantic computations and fully specified actions.
2. Run a bounded amount of evaluation. Record discovered dependency edges and suspend a continuation when values are missing. Never block a worker thread while its dependency waits for that same pool. Preserve the continuation or spill it; restarting a prefix repeatedly is extra work, not linear traversal.
3. Prefer resuming work that can complete/release memory, then descend toward leaves using per-worker depth-first deques with stealing. Keep sufficient independent breadth to occupy CPU/remote workers. Schedule dependency-ready actions according to resource capacity and, when available, measured critical-path estimates. Add fairness so one deep branch does not starve others. This is a sensible initial policy, **not a universal fastest algorithm**.
4. Apply admission budgets to live bytes/continuations, pending edges, materialized values and I/O, not merely a number of roots. A single root can contain a huge graph. Reserve progress capacity for dependencies of admitted nodes; blocked parents must not consume every admission token and deadlock their children.
5. Publish immutable completion records atomically, wake waiters, and release live payloads when no active consumer holds them. Persist result handles and validity metadata before eviction. Allow late consumers to rehydrate without rerunning semantic work; avoid loading output blobs when only metadata is needed.
6. Keep exact completion lookup authoritative. A Bloom filter may accelerate negative lookups but must never suppress a task on a possible false positive. Errors, cancellations and retries require distinct states; a cancelled task is not completed. Retain enough generation/fencing data that a late old attempt cannot overwrite a new result.
7. Detect cycles in the actual dependency/wait graph. A node active in a different worker is not automatically a cycle (shared diamonds are normal). Maintain path-aware checks and/or run SCC checks on unresolved reachable dependencies at quiescence after excluding genuine external waits. Cycle bookkeeping and dynamic-edge costs must be measured separately.

Complexity target: with each reached node evaluated once, edges registered once, expected constant-time hash lookups, and O(1) amortized deque operations, the traversal bookkeeping of an acyclic discovered graph is expected O(V_reached + E_reached). A heap priority queue adds logarithmic scheduling cost. Starlark computation, repeated dependency discovery, cycle detection, hashing, result decoding, storage/network I/O and eviction-induced rehydration are additional costs. A memory budget bounds the hot frontier only if large values/continuations are themselves controllable; it does not erase total O(V+E) persisted metadata or every task's intrinsic working set.

Minimum completion record concept:

`semantic key + semantics/version + dependency-validation identity + result handle + status/generation`

For an action, the reusable identity must bind the actual command/environment, input content tree, toolchain/execution platform and relevant execution/cache semantics. Results must retain output digests and availability information. For analysis/package nodes, keep their recoverable providers/actions and observed dependency closure or a validated manifest. A bare `(label, configuration, done)` is insufficient across changed sources, .bzl files, repo bindings, toolchains or flags.

Important distinction: no duplicate evaluation within one immutable request/generation is feasible; no validation traversal ever across changed snapshots is not. Cross-snapshot reuse must prove input equivalence, using explicit dependency certificates/changed-path indexes instead of trusting yesterday's visited bit. Do not claim an exact whole-workspace content hash is free: use an existing immutable Git base plus tracked overlays/change journals and lazy validated reads if avoiding a full-tree admission scan. Missing-file and directory-membership reads belong in the certificate too.

Sharing model:

- Independent requests/output views, common disk CAS, action-result cache, repository download cache and repository-content cache.
- Optional shared in-flight action/computation registry to coalesce concurrent equivalent work. An action cache alone only deduplicates work after completion; simultaneous cold misses can both execute.
- Cross-worktree results can share when semantic/input identities match even if paths differ, but absolute paths, repository identity, environment and undeclared reads must not be normalized away without proof.
- The sliding window reduces each request's active state. It does not itself deduplicate between processes, remove output isolation, provide snapshot consistency, or remove a need to coordinate cancellation/leases for shared work. This can defer the complex shared evaluator/multi-worktree server rather than make concurrent worktrees irrelevant.

Suggested decision experiment:

- Freeze a released Bazel version plus the inspected master snapshot; compare stock Skymeld, Skymeld+DFS, and the candidate under identical action/cache/resource settings.
- Measure time to first demanded action, total wall time, CPU, peak RSS/heap, live nodes/edges/continuations, cache payload bytes, rehydration bytes, duplicated computation/execution, and correctness. Separate cold caches, warm persistent caches, warm daemon, no-op, one-file edits, shared-dependency edits and multiple concurrent snapshots (N greater than two).
- Include `//...` with no root BUILD, negative patterns, package add/delete, wide/deep/diamond graphs, high-fan-in providers, selects/transitions/toolchains, Bzlmod/extensions, late shared consumers after eviction, generated inputs, discovered inputs, lost blobs/rewinds, conflicts, cancellation and query/cquery/aquery.
- Proceed toward a separate engine only when a prototype removes a demonstrated remaining barrier and preserves semantics with defensible memory/latency gains. Prior targets such as 50% memory / 30% CPU / 10% latency, relayed from earlier research, should be treated as historical gates to reconfirm, not new promises. Earlier simulation counters are not measured Bazel RAM savings.

### Gaps

- Exact compact-record sizes, persistence backend, best scheduling heuristic and eviction thresholds depend on measurements. No source or benchmark establishes a single fastest traversal for all build graphs.
- Snapshot acquisition/validation across Linux/macOS/Windows without scanning every file is a separate correctness design; this research does not establish it as solved.
- Shared completion records are not yet shown to serialize every Bazel semantic value efficiently. Current prior research reportedly found semantic-identity coverage inadequate; preserve that as a failed/inconclusive gate, not evidence of broad reuse.
