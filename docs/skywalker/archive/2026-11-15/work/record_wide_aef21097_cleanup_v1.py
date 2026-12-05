"""Verify wide216's sealed six-directory retirement; default read-only, never replay deleted roots."""
import argparse
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile

import cleanup_wide_aef21097_survey_v1 as cleanup
import record_normalizer_edits_v2 as retained
import update_invocation_status as proof

NAME = 'aef21097-survey-v1'
HELPER_SHA = 'a8288ff24274bb4efc073e44d08129dc41617a3e73fd61e4628e45b87832c397'
RETAINED_HELPER_SHA = 'aaec7d1a1b46870a10a0356094294fb1f859fe3e75046ef0ec7af5ecebb206ea'
require = proof.require


def canonical_sha(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def original_entry(status):
    result = deepcopy(status['post_checkpoint_prototypes']['wide_runfiles_shape_survey_attempts'][NAME])
    result.pop('cache_cleanup', None)
    require(canonical_sha(result) == cleanup.STATUS_ENTRY_SHA, 'Existing complete scoped census entry changed')
    return result


def archive_metadata(row):
    """Validate recorded alias shape lexically; deleted originals are never resolved."""
    relative = row['relative']
    name = Path(relative)
    require(not name.is_absolute() and '..' not in name.parts and name.as_posix() == relative,
            'Unsafe archive relative path')
    source = cleanup.ROOT / name
    require(row['source'] == str(source) and source.is_relative_to(cleanup.ROOT / 'base'),
            'Archive source outside owned base')
    alias = cleanup.KNOWN_ALIASES.get(relative)
    require(row['source_symlink_target'] == alias, 'Unexpected diagnostic alias metadata')
    resolved = cleanup.ROOT / 'base' / alias if alias is not None else source
    require(row['resolved_source'] == str(resolved), 'Diagnostic resolved-source metadata changed')
    require(type(row['original_mode']) is int and 0 <= row['original_mode'] <= 0o7777
            and type(row['archive_mode']) is int and 0 <= row['archive_mode'] <= 0o7777,
            'Invalid diagnostic modes')


def validate(receipt_sha, status):
    require(re.fullmatch('[0-9a-f]{64}', receipt_sha or '') is not None, 'Explicit receipt SHA-256 required')
    check = retained.Evidence()  # Only byte/membership/absence fences, never build_entry.
    check.pin(proof.WORK / 'cleanup_wide_aef21097_survey_v1.py', HELPER_SHA)
    check.pin(proof.WORK / 'cleanup_wide_3ca6_survey_v1.py', cleanup.PRECEDENT_SHA)
    check.pin(proof.WORK / 'cleanup_wide_f862_v5.py', cleanup.SAFETY_SHA)
    check.pin(proof.WORK / 'record_normalizer_edits_v2.py', RETAINED_HELPER_SHA)
    directory = cleanup.DEST
    require(directory.resolve(strict=True) == directory and not directory.is_symlink(), 'Noncanonical cleanup archive')
    receipt = check.read(directory / 'receipt.json', receipt_sha)
    plan = check.read(directory / 'plan.json', receipt['plan_sha256'])
    preserved = check.read(directory / 'preservation.json', receipt['preservation_sha256'])
    archived = check.read(directory / 'recorded-complete-entry.json', receipt['recorded_entry_archive_sha256'])
    require(canonical_sha(archived) == receipt['recorded_entry_sha256']
            == plan['recorded_complete_entry_sha256'] == cleanup.STATUS_ENTRY_SHA,
            'Archived successful census entry changed')
    require(original_entry(status) == archived, 'Current census differs from archived entry')
    targets = [str(cleanup.ROOT / name) for name in cleanup.CHILDREN]
    require(receipt['status'] == 'COMPLETE' and plan['status'] == 'VERIFIED_PLAN'
            and preserved['status'] == 'SEALED' and receipt['removed'] == plan['targets'] == targets
            and plan['namespace'] == str(cleanup.NAMESPACE) and plan['arm'] == cleanup.ARM
            and plan['helper_sha256'] == HELPER_SHA and plan['safety_helper_sha256'] == cleanup.SAFETY_SHA
            and plan['adapted_from'] == {'helper': 'cleanup_wide_3ca6_survey_v1.py', 'sha256': cleanup.PRECEDENT_SHA},
            'Cleanup is not the reviewed fixed six-directory plan')
    require(set(plan['target_identities']) == set(plan['allocated_bytes']) == set(targets)
            and all(isinstance(pair, list) and len(pair) == 2
                    and all(type(value) is int and value >= 0 for value in pair)
                    for pair in plan['target_identities'].values())
            and all(type(value) is int and value >= 0 for value in plan['allocated_bytes'].values())
            and plan['allocated_total'] == sum(plan['allocated_bytes'].values()), 'Allocation/identity proof differs')
    require(all(type(receipt[field]) is int for field in ('free_bytes_before', 'free_bytes_after', 'free_bytes_change'))
            and receipt['free_bytes_before'] >= 0 and receipt['free_bytes_after'] >= 0
            and receipt['free_bytes_change'] == receipt['free_bytes_after'] - receipt['free_bytes_before'],
            'Free-space arithmetic differs')
    expected = {f'removed-{number:02d}.json' for number in range(1, 7)}
    require({path.name for path in directory.glob('removed-*.json')} == expected, 'Removal receipt set differs')
    removals = {}
    for number, target in enumerate(targets, 1):
        path = directory / f'removed-{number:02d}.json'
        row = check.read(path)
        require(row['path'] == target and type(row['owner_directory_modes_repaired']) is int
                and row['owner_directory_modes_repaired'] >= 0 and not os.path.lexists(target),
                'Disposable root recreated or removal receipt changed')
        check.absent.add(Path(target))
        removals[path.name] = check.pin(path)['sha256']
    originals = {row['relative']: row for row in plan['additional_native_evidence']}
    require(len(originals) == len(plan['additional_native_evidence']) == len(preserved['files']),
            'Native archive inventory differs')
    archive_names, archives = set(), {}
    for row in preserved['files']:
        require(row['relative'] in originals, 'Unexpected or duplicate archive row')
        original = originals.pop(row['relative'])
        require(all(row[key] == value for key, value in original.items())
                and row['archive_relative'] == 'native-evidence/' + row['relative'], 'Archive provenance differs')
        archive_metadata(row)
        path = proof.child(directory, row['archive_relative'])
        require(check.pin(path, row['sha256'])['bytes'] == row['bytes']
                and stat.S_ISREG(path.stat().st_mode) and stat.S_IMODE(path.stat().st_mode) == row['archive_mode'],
                'Native archive bytes/modes changed')
        archive_names.add(row['archive_relative'])
        archives[row['relative']] = row
    require(not originals and set(cleanup.KNOWN_ALIASES) <= set(archives)
            and 'base/server/jvm.out' in archives, 'Captured diagnostic archive incomplete')
    require(check.tree(directory) == expected | archive_names
            | {'receipt.json', 'plan.json', 'preservation.json', 'recorded-complete-entry.json'},
            'Cleanup archive membership differs')

    frozen = cleanup.EVIDENCE / 'frozen'
    bundle = check.read(frozen / 'bundle-sha256.json', cleanup.BUNDLE_SHA)
    require(check.tree(frozen) == set(bundle['files']) | {'bundle-sha256.json'}, 'Frozen bundle membership differs')
    for name, digest in bundle['files'].items():
        check.pin(proof.child(frozen, name), digest)
    binding = check.read(cleanup.EVIDENCE / 'survey-v3-run-binding.json', cleanup.RAW_BINDING_SHA)
    capture = cleanup.CAPTURE
    index = check.read(capture / 'capture.json', cleanup.CAPTURE_SHA)
    assessment = check.read(capture / 'assessment.json', cleanup.ASSESSMENT_SHA)
    require(index['assessment_sha256'] == cleanup.ASSESSMENT_SHA
            and check.tree(capture) == set(index['files']) | {'capture.json', 'assessment.json'},
            'Sealed capture membership/binding differs')
    require(len(index['files']) == plan['proofs']['retained_files'] == 32
            and sum(row['bytes'] for row in index['files'].values()) == plan['proofs']['retained_bytes'] == 4636446006,
            'Captured count/byte total differs')
    require(plan['proofs']['bundle_sha256'] == cleanup.BUNDLE_SHA
            and plan['proofs']['capture_sha256'] == cleanup.CAPTURE_SHA
            and plan['proofs']['assessment_sha256'] == cleanup.ASSESSMENT_SHA
            and plan['proofs']['raw_binding_sha256'] == cleanup.RAW_BINDING_SHA
            and plan['proofs']['recorded_entry_sha256'] == cleanup.STATUS_ENTRY_SHA,
            'Planned evidence pins differ')
    for name, row in index['files'].items():
        path = proof.child(capture, name)
        require(check.pin(path, row['sha256'])['bytes'] == row['bytes'], 'Preserved evidence changed')
        source = Path(row['source'])
        if source.is_relative_to(cleanup.ROOT):
            relative = source.relative_to(cleanup.ROOT).as_posix()
            if source.is_relative_to(cleanup.ROOT / 'base'):
                if not name.startswith('executables/'):
                    require(relative in archives and archives[relative]['sha256'] == row['sha256']
                            and archives[relative]['bytes'] == row['bytes'], 'Deleted raw diagnostic lacks exact archive')
            else:
                require(not any(source.is_relative_to(Path(target)) for target in targets)
                        and source.resolve(strict=True).is_relative_to(cleanup.ROOT) and not source.is_symlink()
                        and check.pin(source, row['sha256'])['bytes'] == row['bytes'], 'Retained original raw evidence changed')
    summary = assessment['runfiles_shape_survey']['summary']
    require(archived['status'] == 'COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and assessment['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and assessment['runfiles_shape_survey']['status'] == 'COMPLETE_SCOPED_CENSUS'
            and summary['eligible'] == summary['records'] == summary['complete'] == 23
            and all(summary[name] == 0 for name in ('budget_skipped', 'truncated', 'concurrency_skipped', 'record_limit_skipped'))
            and archived['runfiles_shape_survey'] == assessment['runfiles_shape_survey']
            and archived['executables'] == assessment['executables'] == plan['proofs']['executables']
            and archived['exact_three_upstream_output_bytes'] is True
            and archived['qualification'] == assessment['qualification'] == 'M3_HOLD'
            and archived['performance_claim'] is assessment['performance_claim'] is False,
            'Scoped census/output result changed')
    require(binding == archived['raw_binding'] and binding['status'] == 'SURVEY_V3_RAW_BINDING_PASS'
            and binding['captured_files'] == {name: row['sha256'] for name, row in index['files'].items()}
            and binding['bundle_sha256'] == cleanup.BUNDLE_SHA and binding['capture_sha256'] == cleanup.CAPTURE_SHA
            and binding['assessment_sha256'] == cleanup.ASSESSMENT_SHA
            and binding['heap_qualification'] is binding['paging_coverage'] is binding['whole_object_closure'] is False
            and binding['performance_claim'] is False and binding['qualification'] == 'M3_HOLD',
            'Raw replay qualification/binding changed')
    require(len(assessment['executables']) == 3, 'Three retained executables required')
    for row in assessment['executables'].values():
        require(row['file'].startswith('executables/') and index['files'][row['file']]['bytes'] == row['bytes']
                and index['files'][row['file']]['sha256'] == row['sha256'], 'Executable artifact binding changed')
    check.fence()
    return {'status': 'COMPLETE', 'receipt': proof.link(directory / 'receipt.json'), 'receipt_sha256': receipt_sha,
            'plan': proof.link(directory / 'plan.json'), 'plan_sha256': receipt['plan_sha256'],
            'preservation': proof.link(directory / 'preservation.json'), 'preservation_sha256': receipt['preservation_sha256'],
            'recorded_entry_sha256': cleanup.STATUS_ENTRY_SHA, 'raw_binding_sha256': cleanup.RAW_BINDING_SHA,
            'removed': targets, 'removed_receipts_sha256': removals,
            'retained_capture_files': 32, 'retained_capture_bytes': 4636446006,
            'retained_executables': 3, 'additional_native_archive_files': len(preserved['files']),
            'additional_native_archive_bytes': sum(row['bytes'] for row in preserved['files']),
            'allocated_bytes_before': plan['allocated_total'], 'filesystem_free_bytes_change': receipt['free_bytes_change'],
            'filesystem_free_bytes_after': receipt['free_bytes_after'], 'measurement': receipt['measurement'],
            'source_permission_bits_preserved_as_metadata': True, 'archive_permission_bits_recorded_separately': True,
            'source_symlink_metadata_preserved': True,
            'scope': 'Only six fixed wide216 cache/output directories. The complete 23-record scoped census, '
                     'three exact output artifacts and raw replay remain unchanged. Structural census does not '
                     'establish paging admission, whole closure, heap or performance qualification; M0–M3 remain unchanged.'}, check


def merged_status(status, entry):
    original_entry(status)
    result = deepcopy(status)
    current = result['post_checkpoint_prototypes']['wide_runfiles_shape_survey_attempts'][NAME]
    require('cache_cleanup' not in current or current['cache_cleanup'] == entry, 'Existing cleanup receipt differs')
    current['cache_cleanup'] = deepcopy(entry)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--receipt-sha256', required=True)
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    require(__debug__ and sys.platform == 'linux', 'Ordinary Linux Python required for original-root absence checks')
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    entry, check = validate(args.receipt_sha256, status)
    result = merged_status(status, entry)
    if args.record:
        temporary = None
        try:
            with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                                            prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
                temporary = Path(stream.name)
                json.dump(result, stream, indent=2)
                stream.write('\n')
            check.fence()
            require(proof.STATUS.read_bytes() == before, 'Status changed during verification')
            os.replace(temporary, proof.STATUS)
            temporary = None
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
    print(json.dumps({'status': 'VERIFIED_WIDE216_CLEANUP_RECEIPT', 'status_written': args.record,
                      'survey_status': 'COMPLETE_SCOPED_RUNFILES_CENSUS_PASS', 'milestone_status_changed': False}))


if __name__ == '__main__':
    main()
