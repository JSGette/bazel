"""Record a test-only fresh-definition closure probe and its preserved failed first assertion."""
import argparse
from copy import deepcopy
import json
import subprocess
import record_runfiles_profile_checkpoint as status_io
import update_invocation_status as proof

BASE = '37efb74ca9479cfa0f5d36ee421a35f3cbc44ec5'
TARGET = 'lib/skywalker/NativeConfiguredTargetSerializationProbeTest'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    commit, provenance = proof.validate_snapshot('paging232')
    proof.require(commit['parent'] == BASE and commit['overlay_chain'] == ['paging231', 'paging232'],
                  'Unexpected native probe source chain')
    changed = subprocess.check_output(['git', '-C', str(proof.WORK / 'skywalker'), 'diff',
                                      '--name-only', BASE, commit['revision']]).decode().splitlines()
    proof.require(set(changed) == {'src/test/java/com/google/devtools/build/' + TARGET + '.java',
                                  'src/test/java/com/google/devtools/build/lib/skywalker/BUILD'},
                  'Probe changed production source')
    run, cases, skips, targets = proof.validate_run('paging232-focused', commit)
    proof.require(targets == {TARGET} and len(cases) == 2 and not skips, 'Expected two executed native probe cases')
    log = proof.EVIDENCE / 'paging232-focused' / TARGET / 'test.log'
    proof.require('SKYWALKER_NATIVE_CT\tEXPORTED_PROVIDER_DEPENDENCY\tPASS' in log.read_text(),
                  'Missing actual exported-provider closure record')
    failed = proof.EVIDENCE / 'paging231-focused'
    summary = proof.read_json(failed / 'summary.json')
    proof.require(len(summary['targets']) == 1 and summary['targets'][0]['target'] == TARGET
                  and summary['targets'][0]['failed_testcases'] == 1, 'Prior failure count differs')
    for name, digest in summary['targets'][0]['files'].items():
        proof.require(proof.digest(proof.child(failed / TARGET, name)) == digest, 'Prior failure evidence changed')
    proof.require('unexpected (1): KeyForBuild{label=//exported_closure:defs.bzl' in
                  (failed / TARGET / 'test.log').read_text(), 'Unexpected first-probe failure')
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    proof.require(status['latest_source_revision'] in (BASE, commit['revision']), 'Source advanced')
    entry = {'status': 'FRESH_EXPORTED_DEFINITION_NATIVE_PROBE_PASS', 'source_revision': commit['revision'],
             'snapshot': 'paging232', 'provenance': provenance, 'native_runs': [run],
             'production_source_changed': False, 'full_suite_rerun': False,
             'previous_focused_source': BASE, 'full_suite_source': 'd5210ada236e533d64cd337386049df9a7eacc6c',
             'preserved_failure': {'summary': proof.link(failed / 'summary.json'),
                 'summary_sha256': proof.digest(failed / 'summary.json'),
                 'reason': 'Two exported providers request the same BZL_LOAD key twice; the first assertion incorrectly required one lookup call.'},
             'qualified_observation': 'Native schema and schemaless providers restore with matching freshly loaded definitions, fresh artifact construction and shared aliases. Denying the one distinct definition dependency prevents restoration.',
             'limits': ['Test-only local envelope; definitions remain an explicitly supplied native dependency.',
                        'No production provider paging, lifetime, heap, cross-process validity or performance claim.'],
             'qualification': 'M0_M3_INCOMPLETE'}
    updated = deepcopy(status)
    existing = updated['post_checkpoint_prototypes'].get('fresh_exported_definition_probe')
    proof.require(existing is None or existing == entry, 'Existing probe differs')
    updated['post_checkpoint_prototypes']['fresh_exported_definition_probe'] = entry
    updated['latest_source_revision'] = commit['revision']
    updated['source_state'] = ('Test-only source ' + commit['revision'] + ' adds a passing two-case fresh-definition '
        'provider closure probe. Production source remains equivalent to 37efb74c; its seven-target focused '
        'validation and wide census evidence retain their original bindings. Full 121-target suite/campaign '
        'remain at d5210ada. M0-M3 remain incomplete.')
    updated['latest_evidence']['latest_source_commit'] = provenance['commit']
    updated['latest_evidence']['latest_source_incremental_runs'] = [run['summary']]
    updated['validation_totals'].update(latest_incremental_source_unique_cases=2,
        latest_incremental_source_executed_cases=2, latest_incremental_source_skipped_cases=0)
    if args.record:
        status_io.write_status(before, updated)
    print(json.dumps({'revision': commit['revision'], 'native_cases_passed': 2,
                      'production_source_changed': False, 'recorded': args.record,
                      'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
