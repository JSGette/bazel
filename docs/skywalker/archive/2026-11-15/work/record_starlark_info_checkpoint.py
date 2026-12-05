"""Record the bounded exported-provider codec without claiming configured-target closure."""
import argparse
from copy import deepcopy
import json
import record_runfiles_profile_checkpoint as status_io
import update_invocation_status as proof

BASE = 'a91b427aa57ca54715f82cb9a3ab6107273b8f09'
TARGET = 'lib/skywalker/NativeStarlarkInfoCodecTest'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    commit, provenance = proof.validate_snapshot('paging237')
    proof.require(commit['parent'] == BASE and commit['overlay_chain'] ==
                  ['paging233', 'paging234', 'paging235', 'paging236', 'paging237'], 'Unexpected source chain')
    runs, cases, skips, targets = [], set(), set(), set()
    for label in ('paging237-focused', 'paging237-regression'):
        run, identities, skipped, names = proof.validate_run(label, commit)
        runs.append(run)
        cases |= identities
        skips |= skipped
        targets |= names
    proof.require(targets == {TARGET, 'lib/skywalker/NativeAnalysisObjectCodecsTest',
        'lib/skywalker/NativeConfiguredTargetValueCodecTest',
        'lib/skywalker/NativeConfiguredTargetSerializationProbeTest',
        'lib/packages/PackagesTests', 'lib/packages/StarlarkProviderCodecTest'}, 'Wrong target domain')
    proof.require(len(cases) == 737, 'Native case domain changed')
    failures = []
    for label, reason in (
        ('paging233', 'Compile failure: imported read helper shadowed by envelope read method.'),
        ('paging234', 'Compile failure: generic Class capture in a conditional expression.'),
        ('paging235', 'Five test failures: fixture runtime identity was not a pinned SHA-256.'),
        ('paging236', 'Three test failures: raw evaluator reset omitted loading precomputations; native strong nested-set interner retained arrays.')):
        manifest = proof.WORK / 'build-snapshots' / label / 'candidate-snapshot.json'
        log = proof.EVIDENCE / (label + '-focused.log')
        item = {'source_manifest': proof.link(manifest), 'source_manifest_sha256': proof.digest(manifest),
                'log': proof.link(log), 'log_sha256': proof.digest(log), 'reason': reason}
        saved = proof.EVIDENCE / (label + '-focused')
        if saved.exists():
            summary = proof.read_json(saved / 'summary.json')
            for row in summary['targets']:
                for name, digest in row['files'].items():
                    proof.require(proof.digest(proof.child(saved / row['target'], name)) == digest,
                                  'Preserved failure evidence changed')
            item.update(summary=proof.link(saved / 'summary.json'),
                        summary_sha256=proof.digest(saved / 'summary.json'))
        failures.append(item)
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    proof.require(status['latest_source_revision'] in (BASE, commit['revision']), 'Source advanced')
    entry = {'status': 'BOUNDED_EXPORTED_PROVIDER_FIELD_CODEC_PASS',
        'source_revision': commit['revision'], 'snapshot': 'paging237', 'provenance': provenance,
        'native_runs': runs, 'unique_native_cases': len(cases), 'skipped_cases': len(skips),
        'preserved_failures': failures, 'codec_format': 'strict-exported-starlark-info-v1',
        'supported_fields': ['strings', 'booleans', 'None', 'labels', 'ordinary artifacts',
                             'artifact/string/label depsets', 'nested exported providers'],
        'definition_contract': 'At most 64 explicitly supplied native BUILD-context definitions per operation; exact exported native symbol and 32-byte transitive module digest checked before its fields. Missing definitions return a typed prerequisite. Definitions are not cached by the codec.',
        'bounds': {'fields_per_provider': 1024, 'record_maximum_configurable_bytes': 64 << 20,
                   'tested_record_bytes': 4 << 20, 'tested_declared_allocation_bytes': 64 << 20,
                   'tested_objects': 200000, 'tested_memo_entries': 100000, 'tested_depth': 128},
        'observations': ['Fresh native schema and schemaless definition identity, omitted/None fields and shared artifact/depset aliases survive restoration.',
                         'Native schema arities 0, 5 and 7 restore; guarded provider initializer never runs.',
                         'Missing/changed definitions, unknown fields, table/record/allocation/depth bounds and runtime mismatches reject.',
                         'Original local provider fields and diamond arrays collect after explicitly releasing the ordinary native nested-set interner.'],
        'limits': ['Local codec only; no production configured-target/provider pager integration.',
                   'Definition module lifetime/heap remains caller owned; ordinary native interner remains separate.',
                   'General Go containers, function references, provider-valued depsets, actions and full graph closure remain unsupported.',
                   'No performance, cross-process validity, whole-heap or M0-M3 completion claim.'],
        'full_suite_rerun': False, 'full_suite_source': 'd5210ada236e533d64cd337386049df9a7eacc6c',
        'workload_binary_rebuilt': False, 'qualification': 'M0_M3_INCOMPLETE',
        'recorder_sha256': proof.digest(proof.WORK / 'record_starlark_info_checkpoint.py')}
    updated = deepcopy(status)
    existing = updated['post_checkpoint_prototypes'].get('bounded_exported_provider_fields')
    proof.require(existing is None or existing == entry, 'Existing codec checkpoint differs')
    updated['post_checkpoint_prototypes']['bounded_exported_provider_fields'] = entry
    updated['latest_source_revision'] = commit['revision']
    updated['source_state'] = ('Source ' + commit['revision'] + ' adds a bounded local exported-provider field codec '
        'with explicit native definition dependencies. Six focused/regression targets cover 737 unique JUnit cases; '
        'skips are recorded separately. This is not production provider paging or complete Go closure. '
        'Workload binary remains 37efb74c; full 121-target suite/campaign remain at d5210ada. M0-M3 remain incomplete.')
    updated['latest_evidence']['latest_source_commit'] = provenance['commit']
    updated['latest_evidence']['latest_source_incremental_runs'] = [r['summary'] for r in runs]
    updated['validation_totals'].update(latest_incremental_source_unique_cases=len(cases),
        latest_incremental_source_executed_cases=len(cases - skips), latest_incremental_source_skipped_cases=len(skips))
    if args.record:
        status_io.write_status(before, updated)
    print(json.dumps({'revision': commit['revision'], 'native_cases': len(cases),
        'skipped': len(skips), 'recorded': args.record, 'qualification': 'M0_M3_INCOMPLETE'}))


if __name__ == '__main__':
    main()
