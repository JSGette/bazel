"""Advance the reviewable checkpoint status; keep all milestone gaps explicit."""
from pathlib import Path
import json
import shutil
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parent.parent
out, evidence = root / 'outputs', root / 'work/results'
path = out / 'SkyWalker-status.json'
status = json.loads(path.read_text())
assert status['revision'] == '7b1a5d775cfb32aa95a3c32fd42d20c967171eee'
saved = out / 'skywalker-history/SkyWalker-status-7b1a5d77.json'
assert not saved.exists()
shutil.copyfile(path, saved)
proof = json.loads((evidence / 'skywalker-paging/paging22-binary.json').read_text())
churn = json.loads((evidence / 'skywalker-paging/native-paging-2ff10938-restore-assessment.json').read_text())
m3 = json.loads((evidence / 'skywalker-m3-tests/candidate-2ff10938-v2-evidence-verified/summary.json').read_text())
assert churn['status'] == 'NO_PATHOLOGICAL_CHURN_OBSERVED'
assert all(arm['status'] == 'CAPABILITY_EVIDENCE_PASS' for arm in m3['arms'].values())
unique = set()
for label in ('paging22', 'paging22-regression'):
    for xml in (evidence / 'skywalker-paging' / label).rglob('test.xml'):
        for case in ET.parse(xml).iter('testcase'):
            assert not list(case.iter('failure')) and not list(case.iter('error'))
            unique.add((case.attrib.get('classname'), case.attrib['name']))
status.update(revision=proof['revision'], source_tree=proof['tree'], latest_tested_checkpoint=proof,
    previous_checkpoint_status='skywalker-history/SkyWalker-status-7b1a5d77.json',
    release_scope='Experimental Linux x86_64 build and explicit-test subset; full Bazel compatibility is unproven.',
    source_state='Checkpoint committed locally; subsequent ownership/backend work remains uncommitted. No push or PR.',
    deliverable_artifacts={
        'source_patch': 'SkyWalker-2ff10938.patch',
        'binary_archive': 'SkyWalker-2ff10938-linux-x86_64.tar.gz',
        'provenance': 'SkyWalker-2ff10938-build-provenance.json',
        'checksums': 'SkyWalker-2ff10938-SHA256.json'},
    artifact_note='Unversioned binary/provenance/evidence archives still identify historical16bbe8e; use the versioned artifacts above.')
status['implementation'] += [
    'Native explicit bazel test scheduling preserves test events/results, runfiles, flags, cache behavior and build-to-test transitions.',
    'Exact dependency lease release preserves graph dependencies and other consumers; exhausted discovery cursors release their package payload.',
    'TargetConfiguredEvent stores detached fields so a deferred native BEP transport does not retain the original package.',
    'A live dependency configured-target probe collects the original target/provider map and restores once without live graph decode callbacks.'
]
m1 = status['milestones']['M1']
m1['passed'] += ['Explicit native test command integration: nine protocol/behavior/cache cases pass.',
                 'Exhausted package cursors release their exact lease without losing native dependency tracking.']
m1['missing'] = [
    'All-growing-state byte admission, including keys, edges, reverse dependencies, observers, conflict indexes and discovery history',
    'Production disk-authoritative native graph metadata and bounded active-node registry',
    'Automatic package/configured-target policies and complete result/observer ownership coverage',
    '8/32/128 MiB integrated pressure sweeps, required oversized-working-set behavior and total memory plateau']
m2 = status['milestones']['M2']
m2['passed'] += [
    'Three live package probes include discovery-cursor release and actual deferred BEP transport ownership.',
    'Dependency configured-target/provider weak-GC and native late SQLite hydration pass; action registration and native versions stay intact.']
m2['scope_limits'] = [
    'Store transition/crash campaigns are not native graph order or power-loss proofs.',
    'Package and configured-target lifetime probes are strict native genrule/filegroup test fixtures, not automatic production paging.',
    'Artifact and NestedSet reclamation, arbitrary provider closure and top-level configured-target ownership remain unproven.',
    'Encoded byte reservations and pressure targets are not total frontend memory accounting.']
m3_status = status['milestones']['M3']
m3_status['passed'] += [
    'Pinned rules_go cgo and runfiles tests pass actual bazel test on released Bazel, pinned upstream and candidate.',
    'Candidate forced-action-paging-zero run also passes both uncached tests and exactly-once three generated-header producers.',
    'Candidate and upstream Go SDK, recorded Go commands/environments, generated native configuration and captured native tools match.']
m3_status['missing'] = [
    '100% native persistent identity/observation coverage; forced Go run bypasses11 action registration attempts.',
    '40 cold compatibility-path observations remain; no claim that all restores suspend evaluation asynchronously.',
    'Automatic graph/provider lifetime coverage and complete Go/Datadog storage access traces',
    'Datadog normalizer and wider multi-binary closure (normalizer capability runs in progress)',
    'Full cache/edit/newcomer/output-mode matrix, immutable native sysroot admission and remote minimal-materialization proof',
    'Qualified cost rows under the original M0 measurement protocol']
m3_status['action_paging_observations'] = m3['arms']['action-paging-zero']['snapshots'][0]
m3_status['coverage_note'] = 'Registration attempt counts are not a complete graph identity denominator. Native toolchain files were partly captured post-run.'
status['validation_totals'].update(checkpoint_focused_junit_cases_passed=224,
    checkpoint_regression_junit_cases_passed=2004, unique_junit_cases_across_those_runs=len(unique),
    checkpoint_strict_native_executable_build_checks=8, actual_cgo_runfiles_candidate_invocations=2)
status['restoration_progress_guard'].update(current_status=churn['status'],
    current_worst_cumulative_restores_per_publication=churn['worst_cumulative_restores_per_publication'])
status['post_checkpoint_prototypes'] = {
    'scope': 'Uncommitted native component work, excluded from packaged2ff10938 executable',
    'package_lifecycle': {'snapshot': 'paging24', 'cases_passed': 5,
        'proof': 'On/off/on native commands and changed BUILD generation followed by cold late reuse'},
    'disk_graph': {'snapshot': 'paging26', 'cases_passed': 26,
        'proof': 'Native evaluator diamond, weak node/key reclamation, metadata/versions, clean-reopen and explicit failure guards',
        'limits': 'Strict test codec, serialized synchronous I/O, reservation experiment; not wired into production and not a heap bound'},
    'walkable_value_lease': {'snapshot': 'paging26', 'cases_passed': 7},
    'result_handoff': 'Production finite command ownership under test; not yet included in checkpoint'}
status['next_required_implementation'] = [
    'Finish and verify finite package result ownership through final native command observers.',
    'Expand strictly supported native action payload closure only with identity/lifetime proofs.',
    'Connect disk graph metadata behind native production interfaces without uncharged decoded stubs.',
    'Bound every growing native ownership domain and pass integrated M1/M2 pressure gates.',
    'Complete the original M0-M3 measurement, identity, workload and recovery gates.']
status['latest_evidence'] = {
    'focused': '../work/results/skywalker-paging/paging22/summary.json',
    'regression': '../work/results/skywalker-paging/paging22-regression/summary.json',
    'native_replay': '../work/results/skywalker-paging/native-paging-2ff10938-restore-assessment.json',
    'live_lifetime_proof': '../work/results/skywalker-paging/native-lifetime-proof-snapshot22.json',
    'actual_cgo_runfiles': '../work/results/skywalker-m3-tests/candidate-2ff10938-v2-evidence-verified/summary.json',
    'cgroup_qualification': '../work/results/skywalker-cgroup/bazel-qualification-v1-summary.json',
    'disk_graph_and_leases': '../work/results/skywalker-paging/paging26/summary.json'}
path.write_text(json.dumps(status, indent=2) + '\n')
print(json.dumps({'revision': status['revision'], 'unique_cases': len(unique), 'milestones_complete': False}))
