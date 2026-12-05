"""Promote verified package-pager artifacts while retaining all incomplete milestone gates."""
from pathlib import Path
import json
import shutil

root = Path(__file__).resolve().parent.parent
out = root / 'outputs'
results = root / 'work/results'
path = out / 'SkyWalker-status.json'
status = json.loads(path.read_text())
assert status['revision'] == 'c0a5c4c48e95349e6c477799171d20549b38876f'
history = out / 'skywalker-history/SkyWalker-status-c0a5c4c4-before-a6fbcd6e.json'
assert not history.exists()
shutil.copyfile(path, history)
proof = json.loads((results / 'skywalker-paging/paging43-binary.json').read_text())
guard = json.loads((results / 'skywalker-paging/native-paging-a6fbcd6e-restore-assessment.json').read_text())
assert guard['status'] == 'NO_PATHOLOGICAL_CHURN_OBSERVED'
dual = json.loads((results / 'skywalker-paging/a6fbcd6e-dual-zero-evidence-r2/summary.json').read_text())
assert dual['status'] == 'FUNCTIONAL_AND_DIAGNOSTIC_PASS'
cgo = json.loads((results / 'skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence/summary.json').read_text())
status.update(revision=proof['revision'], source_tree=proof['tree'], latest_tested_checkpoint=proof,
    latest_source_revision='c011bcd166b0233288fe8a8e17e3726f180b0eb8',
    previous_checkpoint_status=history.relative_to(out).as_posix(),
    source_state='Packaged a6fbcd6e fixes the real cold-package announcement failure. Later source c011bcd1 includes the tested invocation-controller prototype and M3 harness; no production Request uses the new capability. All commits local, no push or PR.')
status['implementation'] += [
    'Opt-in strict native genrule/filegroup package paging uses native serialization, label transfer, asynchronous durability/hydration and command-observer pins.',
    'A cold announcement package/configuration restarts BuildDriver before mutating event guards; native configured/analyzed/concluded events stay exactly once.',
    'Optional retained-graph inventory reads raw values without hydration and reports incomplete or unsupported census explicitly.']
status['milestones']['M1']['passed'] += [
    'Actual fixed executable passes all six build stages across dual-zero cold, warm, restart and recursive/no-root cohorts.',
    'Continuous-zero native package/action diamond and deterministic cold-announcement restart pass integration tests.']
status['milestones']['M1']['missing'][2] = 'General Starlark package/configured-target policies and complete result/observer ownership coverage.'
status['milestones']['M2']['passed'].append(
    'Live strict-native package paging passes lifecycle/label-transfer/error/reset and cold-announcement tests; unsupported packages remain explicit.')
m3 = status['milestones']['M3']
m3['missing'][1] = '52 cold compatibility-path observations remain in the latest action-only Go inventory run; not every restore suspends evaluation asynchronously.'
m3['action_paging_observations'] = cgo['action_pager']['snapshot']
m3['action_paging_observation_revision'] = cgo['candidate_revision']
m3['unsupported_registration_attempts'] = cgo['action_pager']['unsupported_registration_attempt_reasons']
m3['retained_graph_inventory'] = status['post_checkpoint_prototypes']['actual_cgo_retained_graph_inventory']
m3['passed'].append('244bc474 action-only cgo/runfiles replay passes with a complete 46,164-node nonhydrating retained graph census; this is not semantic identity coverage.')
status['validation_totals'].update(
    checkpoint_focused_junit_cases_passed=356, checkpoint_regression_junit_cases_passed=2051,
    unique_junit_cases_across_those_runs=2176, checkpoint_strict_native_executable_build_checks=8,
    checkpoint_dual_zero_native_build_stages=6, checkpoint_actual_cgo_runfiles_invocations=0,
    latest_source_focused_cases=375, latest_source_broad_cases=2070,
    latest_source_unique_junit_cases=2195, latest_source_wide_cache_normalizer_protocol_cases=41)
status['restoration_progress_guard']['current_worst_cumulative_restores_per_publication'] = guard['worst_cumulative_restores_per_publication']
status['deliverable_artifacts'] = {
    'source_patch': 'SkyWalker-a6fbcd6e.patch',
    'binary_archive': 'SkyWalker-a6fbcd6e-linux-x86_64.tar.gz',
    'provenance': 'SkyWalker-a6fbcd6e-build-provenance.json',
    'checksums': 'SkyWalker-a6fbcd6e-SHA256.json'}
status['artifact_note'] = 'Use versioned a6fbcd6e artifacts. 244bc474 has a preserved package-paging failure; c0a5c4c4 and earlier artifacts remain unchanged. Later source-only prototypes are explicitly separate.'
status['latest_evidence'].update(
    focused='../work/results/skywalker-paging/paging43-full-focused/summary.json',
    regression='../work/results/skywalker-paging/paging43-regression/summary.json',
    native_replay='../work/results/skywalker-paging/native-paging-a6fbcd6e-restore-assessment.json',
    fixed_dual_zero_native='../work/results/skywalker-paging/a6fbcd6e-dual-zero-evidence-r2/summary.json',
    actual_go_graph_inventory='../work/results/skywalker-m3-tests/candidate-244bc474-action-zero-inventory-evidence/summary.json',
    latest_source_focused='../work/results/skywalker-paging/paging46-full-focused/summary.json',
    latest_source_regression='../work/results/skywalker-paging/paging46-regression/summary.json')
status['post_checkpoint_prototypes']['wide_three'].update(
    status='Frozen v2 upstream runner started; source/cache verification precedes build. Candidate c0a5c4c4 not yet run.',
    candidate_registration_revision='c0a5c4c48e95349e6c477799171d20549b38876f',
    oracle_cases_passed=18, cache_protocol_cases_passed=7,
    resource_admission='../work/results/skywalker-m3-wide-three/upstream-v2-resource-admission.json')
status['next_required_implementation'] = [
    'Complete both frozen wider Datadog v2 capability arms and their source/toolchain/output attestation.',
    'Integrate bounded invocation progress with production discovery and result ownership; completion-only prototype is not a drop-in Request replacement.',
    'Complete production persistent graph identities and handle ownership for the declared Go closure.',
    'Bound all growing native ownership and pass integrated pressure/recovery gates.',
    'Complete original M0-M3 attribution, A/A, statistical, workload, and storage-trace requirements.']
path.write_text(json.dumps(status, indent=2) + '\n')
print(json.dumps({'packaged_revision': proof['revision'], 'source_head': status['latest_source_revision'],
                  'M0_through_M3_complete': False}))
