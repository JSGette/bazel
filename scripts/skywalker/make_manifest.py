"""Create a resolved M0 manifest from actual binaries; never silently substitute releases."""
import argparse
import json
from pathlib import Path
import benchmark


def make(workspace, release, upstream=None, candidate=None, legacy=None,
         case="explicit", blocks=1, cache_state="cold_application", *,
         candidate_source_revision=None, candidate_source_manifest=None):
    arms = []
    if not candidate and (candidate_source_revision or candidate_source_manifest):
        raise ValueError("candidate source provenance requires a candidate binary")
    captured_manifest = None
    if candidate_source_manifest:
        path = Path(candidate_source_manifest).resolve()
        captured_manifest = {"path": str(path), "sha256": benchmark.sha(path)}

    def add(name, binary, flags=(), provenance=None):
        if binary:
            arms.append({
                "name": name,
                "binary": str(Path(binary).resolve()),
                "sha256": benchmark.sha(binary),
                "source_revision": provenance,
                "startup_flags": ["--batch"] if cache_state == "cold_application" else [],
                "build_flags": list(flags),
            })

    add("release_9_3_2", release, provenance="release/9.3.2")
    add("upstream_skymeld", upstream,
        ["--experimental_merged_skyframe_analysis_execution"], benchmark.BASE_COMMIT)
    add("upstream_skymeld_dfs", upstream,
        ["--experimental_merged_skyframe_analysis_execution",
         "--experimental_skyframe_loading_and_analysis_dfs_scheduling"],
        benchmark.BASE_COMMIT)
    add("fork_off", candidate, ["--noexperimental_skywalker"],
        candidate_source_revision)
    add("skywalker", candidate,
        ["--experimental_skywalker", "--experimental_skywalker_target_window=8",
         "--experimental_skywalker_trace"],
        candidate_source_revision)
    for arm in arms:
        if arm["name"] in ("fork_off", "skywalker"):
            arm["source_manifest"] = captured_manifest
            arm["source_provenance"] = ("CALLER_SUPPLIED" if
                candidate_source_revision or captured_manifest else "UNKNOWN_UNVERIFIED")
    add("legacy_release_9_3_1", legacy, provenance="release/9.3.1")
    return {
        "schema_version": 1,
        "base_source_revision": benchmark.BASE_COMMIT,
        "release": "9.3.2",
        "workspace": str(Path(workspace).resolve()),
        "case": case,
        "blocks": blocks,
        "seed": 20261113,
        "cache_state": cache_state,
        "os_cache": "uncontrolled",
        "output_policy": "minimal",
        "jobs": 1,
        "heap_mb": 512,
        "local_memory_mb": 1024,
        "timeout_seconds": 300,
        "sample_interval_seconds": 0.1,
        "confirmation_registered": False,
        "dedicated_cgroup": None,
        "minimum_available_memory_bytes": 2 * 1024**3,
        "minimum_free_disk_bytes": 2 * 1024**3,
        "arms": arms,
        "not_yet_measured": ["no-phase causal latch", "byte admission", "semantic identity coverage",
                             "semantic-ready vs durable-ready", "control/action CPU separation",
                             "remote worker CPU", "cold OS cache"],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, required=True)
    parser.add_argument("--release", type=Path, required=True)
    parser.add_argument("--upstream", type=Path)
    parser.add_argument("--candidate", type=Path)
    parser.add_argument("--candidate-source-revision",
                        help="caller-supplied exact source revision; omitted means unknown")
    parser.add_argument("--candidate-source-manifest", type=Path,
                        help="existing immutable build/source manifest; its actual SHA256 is recorded")
    parser.add_argument("--legacy", type=Path)
    parser.add_argument("--case", choices=("explicit", "recursive_exclusion"), default="explicit")
    parser.add_argument("--blocks", type=int, default=1)
    parser.add_argument("--cache-state", choices=benchmark.CACHE_STATES, default="cold_application")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    value = make(args.workspace, args.release, args.upstream, args.candidate, args.legacy,
                 args.case, args.blocks, args.cache_state,
                 candidate_source_revision=args.candidate_source_revision,
                 candidate_source_manifest=args.candidate_source_manifest)
    benchmark.dump(args.output, value)


if __name__ == "__main__":
    main()
