# SkyWalker current state and remaining work

Historical checkpoint: 15 November 2026. Exported from the [project write-up](https://chatgpt.com/space/page_b4fd045680dc81918b11cb49a614b3ba) on 5 December 2026 for repository preservation. Statements about untracked files and local caches describe the checkpoint date; see [README.md](README.md) for the repository publication update.

# Assessment

**SkyWalker is promising as a Bazel-derived architecture, but M3 is not complete.** It now has a substantial runnable prototype, successful real Go builds, and evidence that selected native values can be evicted and restored correctly. The central remaining question is whether the entire required semantic graph can become recoverable without keeping its decoded objects alive.

My recommendation is to continue with the Bazel-derived implementation. The current evidence supports changing scheduling, ownership and persistence inside Bazel while retaining its frontend and semantics. It does not justify paying the compatibility cost of a new frontend yet. Nor is the implementation a drop-in Skyframe replacement today: its integration reaches beyond the evaluator into analysis, execution, discovery and object lifetimes.

The evidence is strongest for correctness of selected mechanisms. It is weaker for complete graph coverage, and insufficient for a general memory or speed advantage. **M0, M1, M2 and M3 all remain formally incomplete under the existing acceptance gates.** No percentage-complete estimate would be reliable while the largest integration risks remain open.

This is the project checkpoint as of 15 November 2026. Feature work is paused at the user's request.

# Working capabilities

**The basic implementation path exists.** The Bazel-derived prototype contains demand-driven scheduling, lazy discovery for supported cases, sliding-window execution, byte admission, SQLite-backed completion and payload storage, and explicit publication, eviction and restoration mechanisms. These have selected native tests and integration fixtures; they do not yet establish bounded ownership across every object family in a real build.

**Real Go output compatibility has been demonstrated.** The three-target Datadog workload completed with 15,604 native actions and executable bytes identical to the pinned upstream cluster-agent, process-agent and trace-agent outputs. The run published 15,604 action execution results, recorded zero unsupported ordinary result values, zero ordinary pager failures and zero synchronous cold reads. It ended with no resident ordinary result handles. These counters concern action execution results; they do not establish persistence of every configured target, provider or action definition.

**All 23 rich runfiles pages can be cold-restored in a scoped workload.** The original three-target run restored 18 of its 23 published rich pages. An additive fourth target was then registered to consume the tools late, forcing genuine native demand. That workload restored 23/23 pages, executed 15,605 actions including the extra consumer, and preserved the three original executable outputs. It used disabled visibility checks to reference private tools. Because that flag changes configured identities, its native action keys differ from the original run. The original 18/23 result and the failed cross-configuration key comparison remain recorded. The 23/23 result proves that the restoration mechanism works in the added fixture; it does not retroactively complete the original workload's coverage.

**Provider persistence has moved beyond a purely hypothetical design.** The latest committed local codec restores a bounded subset of exported Starlark provider values using explicitly supplied native definitions. It checks a module's transitive digest before restoring that provider's fields, reports a missing definition as a prerequisite, preserves shared artifact/depset values, distinguishes omitted fields from None, and avoids invoking provider initializers. It supports strings, booleans, None, labels, ordinary artifacts, artifact/string/label depsets and nested supported exported providers. Containers, functions, provider-valued depsets and other shapes remain unsupported. This codec is not yet wired into production configured-target paging.

**The validation base is substantial, with distinct scopes.** The latest checkpoint passed 737 unique tests across six focused and upstream regression targets, with no skips. The most recent full 121-target suite belongs to an earlier source checkpoint and recorded 6,076 passed cases plus 32 skips. That earlier checkpoint also passed the finite 10,000-seed dependency campaign. These totals should not be added together or described as a full-suite run of the latest commit.

Earlier scoped normalizer, Go/cgo, edit, reuse and newcomer experiments also passed their recorded output and behavior checks. Their success demonstrates compatibility and cache capabilities for those cases; it does not prove complete persistent semantic-graph reuse.

# Remaining milestones

**M0 — complete the measurement contract.** A small registered instrumentation cohort passed its overhead gate, but general timing and accounting still need closure: action demand, cache resolution, dispatch, worker execution, durable completion, helper CPU and comparable control-memory measurement. The current wide-run resource settings are declared limits, not a complete control-cgroup memory proof. We cannot yet claim a general speed or memory win.

**M1 — bound all growing ownership in the unified pipeline.** The remaining work includes keys, forward and reverse dependencies, observers, conflict tracking, discovery state and Starlark-owned values. A small completed set is useful only if the associated result and validity information remain recoverable. Arbitrary required BUILD and .bzl evaluation still imposes causal work; lazy traversal cannot safely skip it. The registered budget and target-count matrix must pass without hidden retention or a global phase fallback.

**M2 — prove integrated memory behavior and recovery.** Physical paging must cover the actual objects that dominate the graph. The required 1×, 4× and 16× workload experiment still needs to demonstrate a plateau, with the upper confidence bound for the 4×→16× memory ratio at most 1.10. Lifetime, invalidation, package/provider dependencies, crashes, corruption and pressure must work together. The finite dependency campaign and individual codec tests are supporting evidence, not substitutes for this integrated proof.

**M3 — close the real Go semantic graph.** This is the main engineering blocker. The production configured-target codec still supports action-free native filegroups. General Go configured targets, provider contents and action definitions are not fully persisted; some graph paths still retain opaque live values. The census observed 51 exported provider identities across the wide workload, but a census of identities is not serialization of their contents. Ordinary native interners and definition modules also need explicit ownership and accounting.

The remaining M3 qualification requires 100% identity and observation coverage with zero hidden fallback across application-cold, cold graph with warm action cache, restart reuse, resident no-op, local edit, shared-dependency edit and newcomer cases. It must cover explicit and recursive selection with identical exclusions, minimal and toplevel output modes, mixed restoration/recomputation and late provider use. Output, test, action and event semantics must match the baseline. All required costs and storage traces must be reproducible.

**Storage format and shared requests remain later decisions.** SQLite is still the reference backend. There is no measured basis yet for claiming that a database or packed blockstore beats filesystem access end to end. A Buildbarn-inspired packed store is worth testing once real semantic persistence produces representative traces. Likewise, shared repository/content caches do not by themselves make a completed set safe to share between requests: identities, input validity, retention and cancellation ownership must agree.

# Next implementation steps

When work resumes, the priority should be an end-to-end recoverable Go dependency closure. Additional broad build reruns are useful only when they resolve a new question.

1. **Cover the real provider field shapes.** Extend the audited codec path for the immutable containers, structs, numeric values, function references and nested provider/depset shapes actually used by the selected Go closure. Resolve native definitions as explicit lazy prerequisites. Reject unsupported cases visibly. Acceptance: exact native provider identity, field behavior and shared structure after fresh restoration; changed definitions must invalidate reuse.

2. **Connect those codecs to live ownership.** Wire provider/configured-target persistence into the evaluator and pager, together with the action definitions and supporting metadata required by that closure. Release old decoded values only after their complete required state is recoverable. Acceptance: collection of original values followed by successful late native consumption, with no graph lookup that silently borrows the original object.

3. **Prove a complete real target before expanding the matrix.** Start with one representative Go/Datadog target, then include cgo and the wide closure. Keep coverage ledgers for every relevant family. Acceptance: 100% closure coverage, exact baseline outputs and behavior, zero hidden fallback, and successful mixed restore/recompute paths.

4. **Run the remaining cache-state and selection matrix.** Exercise the seven required states, explicit/recursive selection and both output modes under identical controls. Acceptance includes newcomer reuse without a preparatory build and correct invalidation after local/shared edits.

5. **Qualify memory and cost, then choose storage.** Close the M0 accounting gaps and M1/M2 ownership and plateau gates. Only then compare SQLite with packed storage on representative traces and integrated workloads.

The next decisive result is not another isolated codec passing. It is a real Go target whose required semantic objects can be discarded, restored under native identities, and reused correctly through an edit and a restart.

# Checkpoint and evidence

**Source is committed at `425086be9595ab9aa54cd3eeddc3487c2946e56a`** on `skywalker/m0-m3-20261113`. The latest workload binary is still the earlier `37efb74c` build; the newest provider codec has focused/native regression validation rather than a rebuilt wide-workload binary. The last full suite and finite campaign are bound to `d5210ada`.

All feature edits from this work are committed. Twelve pre-existing untracked normalizer benchmark scripts/templates/tests remain preserved. Validation jobs have finished and the isolated validation Bazel server has been shut down.

The completed cleanup removed six stopped output/cache directories from the original page-coverage workload, including its repository caches, and recovered **25,021,906,944 bytes — approximately 25.02 GB or 23.30 GiB**. Its captured executable, telemetry and physical-page evidence remains retained. The separate late-consumer workload caches and active development validation caches remain available. Freed filesystem space is not a claim that the enclosing virtual disk file shrank.

The local evidence index is `outputs/SkyWalker-status.json`. Key retained records are:

- `work/results/skywalker-paging/paging237-commit.json`, plus `paging237-focused/summary.json` and `paging237-regression/summary.json`.

- `work/results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/page-coverage-observations.json`.

- `work/results/skywalker-m3-wide-late-tools/37efb74c-late-tools-v1/scoped-late-tool-observations.json` and the preserved capture assessment.

- `work/results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/cache-cleanup-v1/receipt.json`.

- `outputs/SkyWalker implementation milestones.md`, which retains the acceptance gates.

My assessment is **continue, with the Bazel-derived approach and a strict focus on semantic closure**. Real output parity and cold native restoration are encouraging. The unresolved ownership and representation of providers, modules and action definitions are substantial architectural work. Until those are integrated and the memory/cost gates pass, SkyWalker is an experimental implementation with a credible path forward, not a demonstrated replacement for Bazel or Skyframe.
