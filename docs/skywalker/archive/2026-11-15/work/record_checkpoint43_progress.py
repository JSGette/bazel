"""Record current evidence without promoting an unpackaged checkpoint or closing gates."""
from pathlib import Path
import json

root = Path(__file__).resolve().parent.parent
status_path = root / 'outputs/SkyWalker-status.json'
status = json.loads(status_path.read_text())
proof = json.loads((root / 'work/results/skywalker-paging/paging43-binary.json').read_text())
dual = root / 'work/results/skywalker-paging/a6fbcd6e-dual-zero-evidence-r2/summary.json'
assert json.loads(dual.read_text())['status'] == 'FUNCTIONAL_AND_DIAGNOSTIC_PASS'
cgo = root / 'work/results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence/summary.json'
assert json.loads(cgo.read_text())['status'] == 'CAPABILITY_AND_DIAGNOSTIC_PASS'
status['source_state'] = ('a6fbcd6e committed locally with the cold-package announcement fix; '
    'its real dual-zero executable replay passes all four cohorts. Packaged primary artifact remains c0a5c4c4. '
    'Restricted invocation-controller prototype remains uncommitted and separate from production Request. No push or PR.')
status['post_checkpoint_prototypes']['package_paging_fixed_executable'] = {
    'revision': proof['revision'], 'binary_sha256': proof['binary_sha256'],
    'focused_cases_passed': 356, 'broad_regression_cases_passed': 2051,
    'dual_zero_cohorts_passed': ['cold', 'warm', 'restart', 'recursive-no-root'],
    'dual_zero_build_stages_passed': 6,
    'evidence': '../work/results/skywalker-paging/a6fbcd6e-dual-zero-evidence-r2/summary.json',
    'fixed_failure': '244bc474 BuildDriver dereferenced missing cold PackageValue; now waits before event guard advancement.',
    'limits': ['Strict native package subset only', 'Soft encoded-payload targets, not whole-heap bounds',
               'Graph restart persistence is not implemented', 'No performance claim']}
status['post_checkpoint_prototypes']['actual_cgo_retained_graph_inventory'] = {
    'revision': '244bc474d961dc6ef385b558de3efd9fe92c47e8',
    'status': 'CAPABILITY_AND_DIAGNOSTIC_PASS', 'package_paging': 'OFF',
    'retained_nodes': 46164, 'action_execution_nodes': 38,
    'nonresident_action_handles': 31, 'nonresident_tree_projection_nodes': 1,
    'configured_targets': 10586, 'packages': 125,
    'overflow_or_unknown_or_lifecycle_races': 0,
    'semantic_identity_coverage': 'NOT_ESTABLISHED',
    'evidence': '../work/results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence/summary.json'}
status['post_checkpoint_prototypes']['invocation_dependency_retirement'] = {
    'snapshot': 'paging45', 'production_selected': False, 'source_committed': False,
    'native_cases_passed': 19,
    'focused_run': {'cases': 375, 'failures': 1,
        'finding': 'Existing action diamond sampled asynchronous pressure before any eviction; failure preserved, readiness wait correction awaiting rerun.'},
    'scope': 'Fresh sole fail-fast invocation root, asynchronous exact receipt ledger, two pending slots in fixture; no ordinary semantic dependency retirement or whole-memory claim.',
    'review_note': 'Parallel review ended at agent usage limits; root continued source review and native validation.'}
for failure in [
    '244bc474 actual dual-zero executable crashed on cold package announcement; preserved separately and fixed in a6fbcd6e.',
    'paging44 invocation cached-warning expectation failed: native warnings deliberately do not replay; corrected stored-event and nonstored-warning assertions pass paging45.',
    'paging45 broad focused run has one asynchronous eviction-observation failure; not treated as a passing run.',
    'Runtime archival hit C-drive exhaustion after one verified archive; incomplete second archive did not authorize deletion. Runtime relocation to D is in progress.']:
    if failure not in status['prior_failures_preserved']:
        status['prior_failures_preserved'].append(failure)
status['latest_evidence']['fixed_dual_zero_native'] = '../work/results/skywalker-paging/a6fbcd6e-dual-zero-evidence-r2/summary.json'
status['latest_evidence']['actual_go_graph_inventory'] = '../work/results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence/summary.json'
status['next_required_implementation'] = [
    'Finish verified runtime relocation and rerun the corrected asynchronous-pressure regression.',
    'Qualify the restricted invocation retirement prototype against broader native evaluator tests before production integration.',
    'Package the fixed executable after its remaining standard controls, retaining failed 244 evidence.',
    'Run the frozen wider Datadog v2 capability arms with fresh application caches and verified repository inputs.',
    'Complete production graph ownership/identity support, all-growing-state byte admission, and original M0-M3 measurement/recovery/workload gates.']
status_path.write_text(json.dumps(status, indent=2) + '\n')
print(json.dumps({'status': str(status_path), 'packaged_revision': status['revision'],
                  'fixed_executable_revision': proof['revision'], 'M0_through_M3_complete': False}))
