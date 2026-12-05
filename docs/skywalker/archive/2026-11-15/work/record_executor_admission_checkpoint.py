"""Verify the action pager executor-admission checkpoint; default is read-only."""
import argparse
from copy import deepcopy
import json
import re
import record_runfiles_profile_checkpoint as prior
import update_invocation_status as proof

BASE_REVISION = '50f1451b044395c862d64c981ccf1153efb1e38f'
ENTRY = 'action_pager_executor_admission'
TARGET = 'lib/skywalker/SkyWalkerActionValuePagerTest'
CLASS = 'com.google.devtools.build.lib.skywalker.SkyWalkerActionValuePagerTest'
REQUIRED = {(CLASS, name) for name in (
    'largeByteBudgetCannotOverrunProductionIoQueue',
    'closeRefundsByteAdmittedOperationsWaitingForExecutorSlots',
    'rejectedExecutorReturnsSlotsAndBytesForLaterAcceptedPublication')}
FAILURE_SUMMARY_SHA = 'df2e7ddb72adebef3f27d77159f2a9a5c0a6789de36a4e53f8cdb9d81b80b53c'
FAILURE_LOG_SHA = '454390e2bdc20eff867898b0d4e9f22ed93c6d905bc46a400b2b18542d76861b'
WIDE = '50f1451b-runfiles-paging-v1'
WIDE_CAPTURE_SHA = '48a6db73b754994ff67a99438a4f0731c0184066716adbed564c1f59956dddcb'
WIDE_ASSESSMENT_SHA = 'c47a6399a4bc1c80318e71a2159fe820638311dc0e5f2207cd834d44cdf81df1'


def validate_required(cases, skips):
    proof.require(REQUIRED <= cases - skips, 'Executor admission assertions must execute successfully')


def preserved_failure():
    prior.previous.validate_preserved_capture(
        proof.EVIDENCE / 'paging226-focused-failed', FAILURE_SUMMARY_SHA,
        {TARGET: (49, 1, 1)}, {(CLASS, 'largeByteBudgetCannotOverrunProductionIoQueue'): 1})
    log = proof.EVIDENCE / 'paging226-focused-native.log'
    proof.require(proof.digest(log) == FAILURE_LOG_SHA, 'Reproduction log changed')
    text = log.read_text(encoding='utf-8')
    proof.require('expected: 0' in text and 'but was : 64' in text, 'Reproduction differs')
    root = proof.WORK / 'results/skywalker-m3-wide-three' / WIDE / 'candidate_action_paging_zero-capture'
    proof.require(proof.digest(root / 'capture.json') == WIDE_CAPTURE_SHA
                  and proof.digest(root / 'assessment.json') == WIDE_ASSESSMENT_SHA,
                  'Original wide failure changed')
    capture = proof.read_json(root / 'capture.json')
    for name, pin in capture['files'].items():
        path = proof.child(root, name)
        proof.require(proof.digest(path) == pin['sha256'] and path.stat().st_size == pin['bytes'],
                      'Original wide failure bytes changed')
    return {'wide_capture': proof.link(root / 'capture.json'), 'wide_capture_sha256': WIDE_CAPTURE_SHA,
            'reproduction': proof.link(proof.EVIDENCE / 'paging226-focused-failed/summary.json'),
            'reproduction_sha256': FAILURE_SUMMARY_SHA,
            'observation': 'The frozen wide workload failed restoration before publishing any rich page. '
                           'The deterministic native reproduction paused both workers and registered 128 '
                           'ordinary pages under a 1GiB budget: exactly 64 executor rejections occurred.',
            'diagnosis_scope': 'Queue capacity mismatch is independently reproduced; the raw workload '
                               'reported a wrapped restoration error without its underlying exception.'}


def build_entry(snapshot):
    proof.require(re.fullmatch(r'paging[0-9]+', snapshot) is not None, 'Invalid snapshot')
    commit, provenance = proof.validate_snapshot(snapshot)
    proof.require(commit['parent'] == BASE_REVISION, 'Checkpoint parent differs')
    runs, cases, skips, targets = [], set(), set(), set()
    for label in commit['validation']:
        run, identities, skipped, names = proof.validate_run(label, commit)
        proof.require(run['evidence_kind'] == 'bazel_junit', 'Native JUnit required')
        runs.append(run)
        cases.update(identities)
        skips.update(skipped)
        targets.update(names)
    log = proof.EVIDENCE / (snapshot + '-all-native.log')
    prior.validate_campaign(targets, prior.expected_targets(), cases, skips, log.read_text(encoding='utf-8'))
    validate_required(cases, skips)
    return {'status': 'BOUNDED_EXECUTOR_ADMISSION_NATIVE_PASS', 'snapshot': snapshot,
            'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
            'native_runs': runs, 'native_targets': len(targets), 'native_unique_cases': len(cases),
            'native_passed_cases': len(cases - skips), 'native_skipped_cases': len(skips),
            'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
            'preserved_failure': preserved_failure(), 'qualification': 'M0_M3_INCOMPLETE',
            'performance_claim': False, 'whole_heap_qualified': False,
            'implemented': ['Paging and graph operations share a fixed 32-operation submission limit, '
                            'independent of the byte budget; coalesced maintenance retains queue headroom.',
                            'Operations waiting for slots already own their full byte allowance; '
                            'slot notifications are trampolined to avoid recursive rejection chains.',
                            'Native fixtures cover publication and cold-restoration floods, shutdown '
                            'with slot waiters, exact byte refunds, and successful work after rejection.'],
            'limits': ['This does not bound the existing graph or callers waiting for byte admission.',
                       'The caller still must provide an asynchronous executor with adequate capacity '
                       'for 32 operations and maintenance; arbitrary external executor contention is not supported.',
                       'Wide workload closure, transitive heap bounds, memory plateau and performance '
                       'remain unqualified until their separate registered gates pass.']}


def amended(status, entry):
    proof.require(status['latest_source_revision'] in (BASE_REVISION, entry['source_revision']),
                  'Another source checkpoint was recorded')
    proof.require(status['post_checkpoint_prototypes']['runfiles_admission_profiles']['source_revision']
                  == BASE_REVISION, 'Prior profile proof changed')
    wide = status['post_checkpoint_prototypes']['wide_runfiles_paging_attempts'][WIDE]
    proof.require(wide['capture_sha256'] == WIDE_CAPTURE_SHA
                  and wide['status'] == 'WIDE_RUNFILES_PAGING_CAPABILITY_FAILED',
                  'Original wide failure is not recorded')
    result = deepcopy(status)
    existing = result['post_checkpoint_prototypes'].get(ENTRY)
    proof.require(existing is None or existing == entry, 'Existing admission checkpoint differs')
    result['post_checkpoint_prototypes'][ENTRY] = entry
    result['latest_source_revision'] = entry['source_revision']
    result['source_state'] = (f"Source {entry['source_revision']} is immutable {entry['snapshot']}: "
        f"{entry['native_passed_cases']} native cases passed, {entry['native_skipped_cases']} skipped "
        'across 119 targets. Independent executor admission fixes the reproduced large-budget queue '
        'overflow; the wide-workload retry and whole-closure/heap qualification remain separate.')
    result['latest_evidence']['latest_source_commit'] = entry['provenance']['commit']
    result['latest_evidence']['latest_source_incremental_runs'] = [r['summary'] for r in entry['native_runs']]
    result['validation_totals'].update(latest_incremental_source_unique_cases=entry['native_unique_cases'],
        latest_incremental_source_executed_cases=entry['native_passed_cases'],
        latest_incremental_source_skipped_cases=entry['native_skipped_cases'], latest_full_native_targets=119)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('snapshot')
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    entry = build_entry(args.snapshot)
    before = proof.STATUS.read_bytes()
    after = amended(json.loads(before), entry)
    if args.record:
        prior.write_status(before, after)
    print(json.dumps({'snapshot': args.snapshot, 'revision': entry['source_revision'],
                     'passed': entry['native_passed_cases'], 'skipped': entry['native_skipped_cases'],
                     'recorded': args.record, 'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
