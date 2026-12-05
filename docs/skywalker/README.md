# SkyWalker

SkyWalker is an experimental Bazel-derived implementation of a demand-driven pipeline with lazy discovery, sliding windows, explicit result lifetimes, and persistent graph storage. M0 through M3 remain incomplete under their acceptance gates. The current evidence supports continuing the Bazel-derived approach; it does not yet demonstrate a general memory or speed advantage or full Bazel compatibility.

## Project records

- [Current state, evidence, and remaining work](current-state-2026-11-15.md): the 15 November 2026 checkpoint, exported from the project write-up.
- [Architecture decision](archive/2026-11-15/outputs/SkyWalker%20architecture%20decision.md): research across Skyframe, Skycache, Bonanza, Buck2, Pants, Buildbarn, Buildfarm, BuildGrid, and BuildBuddy.
- [Implementation milestones and acceptance gates](archive/2026-11-15/outputs/SkyWalker%20implementation%20milestones.md): the original prospective plan. Its opening statement that implementation has not started is historical; use the checkpoint above for implementation status.
- [Benchmark contract](benchmark-contract.md) and [machine-readable contract](benchmark-contract.json).
- [Experiment archive](archive/2026-11-15/README.md): research notes, orchestration sources, status ledger, and selected evidence summaries with a content manifest.

## Publication checkpoint — 5 December 2026

Implementation work remains paused at source commit `425086be9595ab9aa54cd3eeddc3487c2946e56a`. This publication adds the twelve previously untracked normalizer edit, minimal-edit, newcomer, and reuse benchmark scripts, tests, and registration templates, plus the project records and historical experiment archive. It does not change the Java implementation or mark any milestone complete.

The four added benchmark test modules passed 99 tests with no skips under Ubuntu WSL:

```sh
cd scripts/skywalker
python3 -B -m unittest -q \
  test_m3_normalizer_edits test_m3_normalizer_minimal_edits \
  test_m3_normalizer_newcomer test_m3_normalizer_reuse
```

The benchmark entrypoints require Linux. Their registration templates retain explicit `REGISTER_*` placeholders and historical seed paths that must be supplied or reviewed for a new experiment. No Bazel build or workload matrix was rerun for publication. The 737-test latest-source result and earlier full-suite result retain their distinct source bindings in the checkpoint write-up.

The archive preserves authored work and compact evidence; binaries, caches, bulk execution logs, raw datasets, and copied dependencies remain outside Git. Existing historical paths in archived records identify the original local evidence rather than files guaranteed to exist in this checkout.
