# SkyWalker experiment archive

This is a historical workspace archive for the 15 November 2026 checkpoint at `425086be9595ab9aa54cd3eeddc3487c2946e56a`, preserved on 5 December 2026. See the [current-state write-up](../../current-state-2026-11-15.md) for conclusions and remaining work.

## Contents and provenance

The [manifest](manifest.json) records the original workspace-relative path, byte length, and SHA256 of 426 copied files (10,356,772 bytes). The same relative layout is preserved here. Files were copied byte-for-byte; the local `.gitattributes` disables text normalization to preserve these hashes. The manifest excludes itself and the archive README and attributes file.

- `outputs/`: original architecture and milestone documents, the full status ledger, write-up receipt, and published binary provenance/checksum records. Binary records describe historical packages, not binaries shipped in this archive.
- `work/research_notes/SkyWalker architecture decision/`: seven unique authored research and planning notes. Duplicate planning copies and raw chat exports are excluded.
- Top-level `work/` files: all authored Python, shell, PowerShell, and Starlark helpers and the original environment inventory. These include experiment preparation, execution, capture, verification, recording, and cleanup tools, together with their tests.
- `work/results/skywalker-paging/`: latest source checkpoint and mirror records, focused/regression summaries, preceding failed iterations, and the earlier full-suite and finite-campaign summaries.
- `work/results/skywalker-m3-wide-three/`: original wide-run registration, assessment, page coverage, cleanup records, and exact generated runner source.
- `work/results/skywalker-m3-wide-late-tools/`: scoped late-tool restoration observations, the preserved cross-configuration comparison failure, registration and capture records, and generated activation/oracle source.

The original wide run's 18/23 restoration coverage and the late-tool fixture's scoped 23/23 result remain separate. The latter changed configured identities and did not pass the comparison against the original key domain. No failed result was rewritten as a pass.

## Historical scripts and omitted artifacts

These are preserved experiment sources, not a portable installation or a ready-to-run benchmark bundle. Many helpers use absolute Windows/WSL paths, frozen captures, toolchain installations, or source snapshots from the original workspace. Some perform storage creation, mounting, cleanup, or process shutdown. Review paths and preconditions before adapting a helper; importing or executing an arbitrary archived test is not a supported validation command.

The publication tested the four new normalizer benchmark modules in the live `scripts/skywalker` directory. It did not rerun this historical helper collection or the native Bazel suite.

Raw execution logs, full captured payloads, workload datasets, dependency checkouts, binaries, caches, disk images, Git index files, duplicate source patches/snapshots, and chat-history exports are not included. Bulk retained evidence remains in the original workspace. Consequently, these summaries and manifests support inspection and provenance but cannot independently reproduce every historical run or re-verify every referenced artifact from this archive alone.

The JSON status ledger and historical helpers retain their original paths and dates. Their descriptions of untracked files, live caches, and local processes are checkpoint observations, not a current environment inventory. Source and documentation publication does not complete M0, M1, M2, or M3.
