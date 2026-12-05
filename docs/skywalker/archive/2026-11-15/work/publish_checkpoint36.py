"""Publish checkpoint36 facts while preserving old artifacts and open milestone gates."""
from pathlib import Path
import json
import shutil

root = Path(__file__).resolve().parent.parent
out = root / 'outputs'
results = root / 'work/results'
status_path = out / 'SkyWalker-status.json'
status = json.loads(status_path.read_text())
assert status['revision'] == '2ff10938d46187dcf2d20748272236ad604ac81f'
history = out / 'skywalker-history/SkyWalker-status-2ff10938-before-c0a5c4c4.json'
assert not history.exists()
shutil.copyfile(status_path, history)
proof = json.loads((results / 'skywalker-paging/paging36-binary.json').read_text())
cgo = json.loads((results / 'skywalker-m3-tests/candidate-c0a5c4c4-tree-zero-evidence/summary.json').read_text())
guard = json.loads((results / 'skywalker-paging/native-paging-c0a5c4c4-restore-assessment.json').read_text())
assert cgo['status'] == 'CAPABILITY_EVIDENCE_PASS' and cgo['paging_progress_observed']
assert guard['status'] == 'NO_PATHOLOGICAL_CHURN_OBSERVED'
status.update(revision=proof['revision'], source_tree=proof['tree'], latest_tested_checkpoint=proof,
              previous_checkpoint_status=str(history.relative_to(out)).replace('\\', '/'),
              source_state='Checkpoint36 committed locally; subsequent package/graph/diagnostic changes are uncommitted. No push or PR.')
status['implementation'] += [
    'Final command observers own explicit package-result leases through afterCommand/commandComplete cleanup.',
    'Supported local tree outputs serialize through the native action codec; ARTIFACT nodes retain a projection handle instead of the decoded child map.',
    'A separate experimental disk graph drives native memoizing evaluation/invalidation with lazy metadata views and explicit wrapper reservations; production factories do not select it.']
status['milestones']['M1']['passed'] += [
    'Tree-payload and artifact-projection GC, late hydrate, on/off/on commands and changed producer generations pass native tests.',
    'Finite top-level package result ownership survives callbacks/reset and closes after command observers.']
status['milestones']['M2']['passed'] += [
    'Tree projection retains parent leases without duplicate page publication; old and new producer generations remain separate.',
    'Strict package page envelope component binds runtime/schema/registry/key and checks page framing; automatic package paging remains disabled.']
status['milestones']['M2']['scope_limits'][2] = (
    'Supported ordinary local tree maps have reclamation proofs; arbitrary artifacts, NestedSets/providers and top-level configured-target ownership remain unproven.')
m3 = status['milestones']['M3']
m3['passed'].append('Checkpoint36 forced-zero replay passes both real uncached cgo/runfiles tests; four prior tree registration rejections are eliminated.')
m3['missing'][0] = '100% native persistent identity/observation coverage; latest forced Go run bypasses seven action registration attempts.'
m3['missing'][1] = '26 cold compatibility-path observations remain; no claim that every restore suspends evaluation asynchronously.'
m3['action_paging_observations'] = cgo['snapshots'][0]
m3['action_paging_observation_revision'] = proof['revision']
m3['unsupported_registration_attempts'] = cgo['unsupported_registration_attempts']
m3['normalizer_evidence_revision'] = '2ff10938d46187dcf2d20748272236ad604ac81f'
status['validation_totals'].update(
    checkpoint_focused_junit_cases_passed=305, checkpoint_regression_junit_cases_passed=2034,
    unique_junit_cases_across_those_runs=2125, checkpoint_strict_native_executable_build_checks=8,
    actual_cgo_runfiles_candidate_invocations=3, checkpoint_actual_cgo_runfiles_invocations=1,
    python_cgo_and_normalizer_oracle_cases=37)
status['next_required_implementation'] = [
    'Integrate and verify automatic strict native package paging with label transfer and command-observer pins.',
    'Fix native disk-graph reverse-dependency restoration exposed by dirty-node pruning, then qualify active-state limits.',
    'Inventory actual retained Go graph types without hydrating cold values; complete provider/identity closure.',
    'Bound all growing native ownership domains and pass integrated M1/M2 pressure gates.',
    'Complete wider Datadog closure and the original M0-M3 measurement, identity, workload and recovery gates.']
status['latest_evidence'].update(
    focused='../work/results/skywalker-paging/paging36-full-focused/summary.json',
    regression='../work/results/skywalker-paging/paging36-regression/summary.json',
    native_replay='../work/results/skywalker-paging/native-paging-c0a5c4c4-restore-assessment.json',
    actual_cgo_runfiles='../work/results/skywalker-m3-tests/candidate-c0a5c4c4-tree-zero-evidence/summary.json',
    current_go_toolchain='../work/results/skywalker-m3-tests/candidate-c0a5c4c4-tree-zero-toolchain-attestation/attestation.json',
    disk_graph_and_leases='../work/results/skywalker-paging/paging36-full-focused/summary.json',
    post_checkpoint_hardening_and_dirty_pruning='../work/results/skywalker-paging/paging38/summary.json')
status['restoration_progress_guard']['current_worst_cumulative_restores_per_publication'] = guard['worst_cumulative_restores_per_publication']
status['deliverable_artifacts'] = {
    'source_patch': 'SkyWalker-c0a5c4c4.patch',
    'binary_archive': 'SkyWalker-c0a5c4c4-linux-x86_64.tar.gz',
    'provenance': 'SkyWalker-c0a5c4c4-build-provenance.json',
    'checksums': 'SkyWalker-c0a5c4c4-SHA256.json'}
status['artifact_note'] = 'Use versioned c0a5c4c4 artifacts above. Older unversioned and 2ff10938 artifacts remain unchanged.'
status['post_checkpoint_prototypes'] = {
    'scope': 'Excluded from packaged c0a5c4c4 executable; status at capture, not completed milestone work.',
    'package_body_hardening': {'snapshot': 'paging38', 'cases_passed': 25,
                              'automatic_paging': False, 'arbitrary_untrusted_decode_supported': False},
    'disk_change_pruning': {'snapshot': 'paging38', 'cases': 35, 'failures': 1,
                           'finding': 'Native reverse-dependency small-cardinality representation restore; repair pending.'},
    'wide_three': {'status': 'Prepared frozen r2 harness; upstream capability invocation in progress',
                   'oracle_cases_passed': 18, 'candidate_registration_revision': '68209348951f6ec1d915d35bcb7b5d81f3002843'},
    'active_state_limits_and_cold_graph_inventory': 'Implementation in progress; no new memory or coverage claim.'}
status['prior_failures_preserved'] += [
    'paging31 two directly invalidated hermetic fixtures rejected; corrected nonhermetic identity cases pass.',
    'paging33 package test compile failed because frozen overlay omitted test BUILD dependencies; corrected overlay34 passes.',
    'paging35 new capacity retry fixture raced ReferenceQueue enqueueing; corrected ownership-await fixture passes36.',
    'paging38 real dirty-node pruning exposes invalid small-cardinality reverse-dependency restoration; failed run preserved.']
status_path.write_text(json.dumps(status, indent=2) + '\n')
print(json.dumps({'status': str(status_path), 'revision': proof['revision'],
                  'M0_through_M3_complete': False, 'previous_status': str(history)}))
