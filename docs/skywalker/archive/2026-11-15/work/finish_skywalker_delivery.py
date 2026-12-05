"""Assemble reviewed result evidence, without relabeling component checks as milestone passes."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import zipfile

root = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
runtime = Path('/mnt/skywalker-20261113')
results = root / 'work/results'
stage = results / 'skywalker-delivery'
out = root / 'outputs'

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

for name in ('skywalker-m0-controls', 'skywalker-m0-final', 'skywalker-native',
             'skywalker-store', 'skywalker-go'):
    shutil.copytree(results / name, stage / name, dirs_exist_ok=True)

skipped = {'base', 'disk-cache', 'links', 'repo-cache', 'repo-contents', 'tmp', 'user'}
for cohort in (runtime / 'evidence').glob('m0-*'):
    for directory, dirs, files in os.walk(cohort):
        dirs[:] = [name for name in dirs if name not in skipped]
        for name in files:
            source = Path(directory) / name
            if source.is_symlink():
                continue
            target = stage / 'raw-native-controls' / cohort.name / source.relative_to(cohort)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)

retention = json.loads((stage / 'skywalker-native/retention-records.json').read_text())
native = json.loads((stage / 'skywalker-native/summary.json').read_text())
m0 = json.loads((stage / 'skywalker-m0-final/summary.json').read_text())
go = json.loads((stage / 'skywalker-go/summary.json').read_text())
assert m0['total_current_control_checks'] == 27
assert native['overall_outcomes'] == {'passed': 281}
assert all(row['status'] == 'FUNCTIONAL_PASS' for row in m0['cohorts'])
final_go = next(row for row in go['arms'] if row['arm'] == 'm3-skywalker_final14')
baseline_go = next(row for row in go['arms'] if row['arm'] == 'm3-upstream_skymeld-v2')
assert final_go['strict_bep_reassessment']['success']
assert final_go['output_oracle']['sha256'] == baseline_go['output_oracle']['sha256']

status = {
    'schema': 'skywalker-implementation-gate-status-v1',
    'revision': '16bbe8ef0468f4004713079409f65f8f4dde28cf',
    'branch': 'skywalker/m0-m3-20261113',
    'source_base': '86c127470f4b0ab25a066788d8436e5cde1e9a0d',
    'requested_scope': 'M0 through M3',
    'overall_status': 'INCOMPLETE: native memory lifetime gate remains unresolved',
    'implementation': [
        'Experimental Bazel-derived build path with lazy explicit/recursive root discovery and native BuildDriver execution in one merged evaluation.',
        'Demanded cache-miss actions finish while unrelated discovery remains blocked, across 100 seeded orders.',
        'Per-completion root-window refill; native frontend, actions, conflict checks and event consumers retained.',
        'SQLite transactional completion-store component with typed candidate keys, checksums, durable closure, pins, GC and encoded-byte reservations.',
        'Native serialization and retention probes, reproducible differential harness, pinned real-workload commands.'],
    'milestones': {
        'M0': {'status': 'PARTIAL; measurement qualification HOLD',
               'passed': ['24 harness tests, including all four required deliberate oracle faults',
                          '27 current functional build checks: 15 released/upstream plus 12 final candidate off/on',
                          'Strict expected outputs, producer counts, immutable inputs and complete target-pattern event closure'],
               'missing': ['Verified short-lived-process and control/action attribution',
                           'Dedicated control/action cgroups and valid aggregate memory accounting',
                           'A/A instrumentation overhead confidence bound and preregistered confirmation sampling'],
               'performance_claim': False},
        'M1': {'status': 'PARTIAL; native bounded-memory/durable-reuse gate NOT MET',
               'passed': ['One native pipeline and genuine causal discovery/execution overlap',
                          '24 core integration tests; 100 seeded discovery-order builds',
                          'Explicit-target, recursive no-root-BUILD, exclusions, shared action and unused-action cases'],
               'missing': ['All-growing-state byte admission', 'Persistent native node/edge/value handles',
                           'Native late-consumer rehydration without semantic reevaluation',
                           '8/32/128 MiB forced-eviction sweeps and required oversized-value behavior'],
               'retention_records': retention,
               'retention_scope': 'Post-build graph counts with window8 and fixed-shape fixtures. These are structural retention evidence, not a measured heap/RSS ratio.'},
        'M2': {'status': 'PARTIAL COMPONENTS; native lifetime gate NOT IMPLEMENTED',
               'passed': ['20 budget/store primitive tests', '10,000 sequential actual-store transitions',
                          '1,000 process-crash trials with WAL frames at three publication cutpoints',
                          'Tiny native codec/provider identity probe and captured serialized bytes'],
               'missing': ['Native eviction/restore identity and observation validation',
                           '10,000 native graph/request orders', 'Integrated fixed-shape memory plateau <=1.10',
                           'PackageValue codec closure; local configured-target lifetime support'],
               'scope_limits': ['Store transitions are not native graph orders',
                                'Process-crash trials are not power-loss durability',
                                'Native probe never evicts the live graph',
                                'Encoded-byte reservations are not total frontend memory accounting']},
        'M3': {'status': 'CAPABILITY PROBE ONLY; closure gate NOT MET',
               'passed': ['Final executable builds and executes pinned rules_go pure-Go hello',
                          'Output executable byte-identical to pinned upstream build',
                          'Strict BEP, immutable input and binary checks pass'],
               'output_sha256': final_go['output_oracle']['sha256'],
               'missing': go['not_run'],
               'performance_claim': False}
    },
    'validation_totals': {'native_junit_testcases_passed': 281,
                          'harness_testcases_passed': 24,
                          'seeded_native_builds_inside_one_testcase': 100,
                          'current_functional_control_build_checks': 27,
                          'store_state_transitions': 10000, 'process_crash_trials': 1000},
    'next_required_implementation': [
        'Replace both native graph and completed shared-action ownership of ActionExecutionValue with one typed ready/durable handle.',
        'Force eviction in a real early/late-consumer action fixture; prove exactly one producer and actual native hydration.',
        'Move growing graph indexes/edges, discovery history, package data, result observers and conflict indexes behind charged/persistent handles.',
        'Re-run M1 byte-window/late-reuse gates, then M2 native identity/pressure gates before expanding the M3 closure.'],
    'next_slice_details': 'skywalker-native/retention-owners-and-next-slice.json',
    'storage_decision': 'SQLite is the tested reference component. Packed blockstore is deferred until valid native lifetime integration and representative traces; no filesystem-versus-database speed claim.',
    'prior_failures_preserved': [
        'Candidate06 omitted required target-pattern expansion despite successful outputs; strict reassessment records six failures.',
        'Candidate06 pure-Go run failed on early progress-event repository mapping; repaired in final.',
        'First process-crash campaign stopped on native-library temporary-file exhaustion; separately documented successful 1000-trial campaign followed.',
        'Earlier native alias and exclusion-oracle mistakes retained with corrections.'],
    'release_scope': 'Experimental Linux x86_64 build-only subset, not a fully Bazel-compatible release.',
    'source_state': 'Clean local commit; no push or PR created.',
    'evidence_note': 'All numerical timings are descriptive validation timings. Raw historical records remain unchanged; the latest reassessment controls their interpretation.'
}
(out / 'SkyWalker-status.json').write_text(json.dumps(status, indent=2) + '\n')
shutil.copyfile(out / 'SkyWalker-status.json', stage / 'status.json')
hashes = {str(path.relative_to(stage)): sha(path) for path in sorted(stage.rglob('*'))
          if path.is_file() and path != stage / 'evidence-sha256.json'}
(stage / 'evidence-sha256.json').write_text(json.dumps(hashes, indent=2) + '\n')
archive = out / 'SkyWalker-evidence.zip'
with zipfile.ZipFile(archive, 'w', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as package:
    for path in sorted(stage.rglob('*')):
        if path.is_file():
            package.write(path, str(path.relative_to(stage)))
with zipfile.ZipFile(archive) as package:
    assert package.testzip() is None
    for name, digest in hashes.items():
        assert hashlib.sha256(package.read(name)).hexdigest() == digest, name
with tarfile.open(out / 'SkyWalker-linux-x86_64.tar.gz', 'r:gz') as package:
    assert hashlib.file_digest(package.extractfile('skywalker-16bbe8e-linux-x86_64'), 'sha256').hexdigest() == '24643579fb94c44de622dd1b048938509e2a6e3b10fd3b1fa31e1a00344cdb19'
    assert package.extractfile('build-provenance.json').read() == (out / 'SkyWalker-build-provenance.json').read_bytes()
delivery_files = ['SkyWalker-16bbe8e.patch', 'SkyWalker-linux-x86_64.tar.gz',
                  'SkyWalker-build-provenance.json', 'SkyWalker-status.json', 'SkyWalker-evidence.zip']
checksums = {name: {'sha256': sha(out / name), 'bytes': (out / name).stat().st_size} for name in delivery_files}
(out / 'SkyWalker-SHA256.json').write_text(json.dumps(checksums, indent=2) + '\n')
print(json.dumps({'evidence_files': len(hashes), 'output_checksums': checksums,
                  'archive_integrity': 'PASS', 'milestones_complete': False}, indent=2))
