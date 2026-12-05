"""Publish the tested checkpoint without implying completion of the M0-M3 request."""
from pathlib import Path
import json
import shutil

root = Path(__file__).resolve().parent.parent
out = root / 'outputs'
work = root / 'work'
status_path = out / 'SkyWalker-status.json'
old = json.loads(status_path.read_text())
assert old['revision'] == '16bbe8ef0468f4004713079409f65f8f4dde28cf'
history = out / 'skywalker-history'
history.mkdir(exist_ok=True)
saved = history / 'SkyWalker-status-16bbe8e.json'
assert not saved.exists()
shutil.copyfile(status_path, saved)
proof = json.loads((work / 'results/skywalker-paging/paging10-binary.json').read_text())
churn = json.loads((work / 'results/skywalker-paging/native-paging-7b1a5d77-restore-assessment.json').read_text())
assert churn['status'] == 'NO_PATHOLOGICAL_CHURN_OBSERVED'
old.update(revision=proof['revision'], source_tree=proof['tree'],
           overall_status='INCOMPLETE: continued implementation; total native graph byte bound remains unresolved',
           latest_tested_checkpoint=proof,
           source_state='Checkpoint committed locally; subsequent work in progress; no push or PR',
           release_scope='Experimental Linux x86_64 build-only checkpoint. Explicit test-command support is work in progress.',
           previous_checkpoint_status='skywalker-history/SkyWalker-status-16bbe8e.json')
old['implementation'] += [
    'Native DONE nodes and completed shared-action state use one durable action payload reference.',
    'Asynchronous hydration and generation-scoped leases survive dependency restarts and compute-state drops.',
    'Typed progress callbacks retain pins; failure/reset/interrupt and unchecked initialization cleanup release after quiescence.',
    'Resident-only label lookup and teardown avoid recursive hydration; explicit label transfer preserves canonical identities.',
    'A live dependency-package probe collects original package/rule objects, then restores once from SQLite without BUILD reevaluation.',
    'Complete local native genrule/filegroup configured-target codec probe passes seven configured identities with two independent decodes.'
]
m0 = old['milestones']['M0']
m0['passed'] += ['Four native linux-sandbox actions plus three short-lived helpers each pass exact cgroup placement and whole/control/action CPU reconciliation; owned cohort quiesces and cleans up.']
m0['missing'] = [
    'Instrumentation overhead A/A confidence gate and preregistered confirmation sampling',
    'Account for qualification observer/launcher costs in decision measurements',
    'General persistent-worker/remote/fallback executor attribution and controlled shared-page/cache comparisons'
]
m0['qualification_scope'] = 'Narrow functional local-sandbox accounting only; measurement/economic claims remain HOLD.'
m1 = old['milestones']['M1']
m1['passed'] += [
    'Native action late-consumer and shared-owner eviction/restore, weak GC, exactly one producer, and checked missing-payload failures',
    'Restart working-set pinning fixes real executable restoration churn; all eight strict native replay checks pass',
    'Narrow test-only live dependency-package closure restoration without BUILD reevaluation'
]
m1['missing'] = [
    'All-growing-state byte admission, including keys, edges, reverse deps, observers, conflict indexes and discovery history',
    'Disk-authoritative completed-node metadata and bounded active-node registry',
    'Production package/configured-target lifetime policies and explicit release of long-lived discovery leases',
    '8/32/128 MiB integrated forced-eviction sweeps, oversized working-set behavior and total memory plateau'
]
m1['payload_target_scope'] = 'Soft encoded action-payload target; explicitly not a total graph or heap limit.'
m2 = old['milestones']['M2']
m2['status'] = 'PARTIAL NATIVE ACTION/PACKAGE PROOFS; general identity/pressure gate NOT MET'
m2['passed'] += [
    'Native action identity/late-reuse, cancellation isolation, generation ownership, reset and storage-failure regressions',
    'Dependency-package weak-GC and canonical label identity after manual eviction and one SQLite hydration',
    'Complete configured-target provider/action/metadata codec roundtrips without live graph decode callbacks'
]
m2['missing'] = [
    '10,000 native graph/request orders and integrated fixed-shape memory plateau <=1.10',
    'Production package and configured-target lifetime coverage, including top-level observers/BuildDriver wrappers',
    'General persisted native metadata/observation/identity validity, pressure and recovery coverage'
]
m2['scope_limits'] = [
    'Store transitions are not native graph orders; process-crash trials are not power-loss durability',
    'Package live eviction is a narrow test-only ownership probe, not an automatic production policy',
    'Configured-target codec success does not yet prove live configured-target eviction',
    'Encoded-byte reservations and pressure targets do not account for total frontend memory'
]
old['validation_totals'] = {
    'checkpoint_focused_junit_cases_passed': 185,
    'checkpoint_regression_junit_cases_passed': 1980,
    'unique_junit_cases_across_those_runs': 2005,
    'seeded_native_builds_inside_one_testcase': 100,
    'checkpoint_strict_native_executable_build_checks': 8,
    'zero_target_paging_statistics_snapshots': 6,
    'cgroup_functional_actions': 4,
    'short_lived_helpers_per_action': 3,
    'historical_store_state_transitions': 10000,
    'historical_process_crash_trials': 1000
}
old['restoration_progress_guard'] = {
    'previous_checkpoint_status': 'FAIL_PROGRESS_CHURN',
    'previous_worst_cumulative_restores_per_publication': 121164.66666666667,
    'current_status': churn['status'],
    'current_worst_cumulative_restores_per_publication': churn['worst_cumulative_restores_per_publication'],
    'performance_claim': False,
    'scope': 'Finite native fixtures; progress guard, not qualified economic threshold'
}
old['next_required_implementation'] = [
    'Prove dependency configured-target/provider closure reclamation and native late hydration',
    'Release exhausted discovery payload ownership without losing dependency tracking or restart correctness',
    'Persist growing graph metadata and boundedly admit all native ownership domains',
    'Implement and validate native explicit test-command semantics, then pinned cgo/runfiles and Datadog matrix',
    'Complete the original M0-M3 gates before claiming milestone completion'
]
old['next_slice_details'] = '../work/results/skywalker-paging/next-native-lifetime-design.json'
old['prior_failures_preserved'] += [
    'cd920725 executable passed outputs/events but thrashed during hydration; failed progress reassessment retained',
    'paging08 package progress callback and configured-target inventory failures retained',
    'paging09 cold-publication test scheduling assumption and ownerless nested-set codec failure retained'
]
old['latest_evidence'] = {
    'focused': '../work/results/skywalker-paging/paging10/summary.json',
    'regression': '../work/results/skywalker-paging/paging10-regression/summary.json',
    'native_replay': '../work/results/skywalker-paging/native-paging-7b1a5d77-restore-assessment.json',
    'cgroup_qualification': '../work/results/skywalker-cgroup/bazel-qualification-v1-summary.json'
}
status_path.write_text(json.dumps(old, indent=2) + '\n')
print(json.dumps({'status': str(status_path), 'revision': old['revision'], 'complete': False}))
