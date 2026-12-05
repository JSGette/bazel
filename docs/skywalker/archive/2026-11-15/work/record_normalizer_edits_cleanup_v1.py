"""Verify sealed edit-cache retirement and recording recovery; never replay live caches.

Default is read-only. --record adds only cache_cleanup and recording_recovery to
the already-recorded six-cell capability entry, using a status compare-and-swap.
"""
import argparse
from copy import deepcopy
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile

import cleanup_normalizer_edits_d726_v1 as cleanup
import record_normalizer_edits_v2 as recording
import update_invocation_status as proof

HELPER_SHA = 'c7c159f02a92323c7af01f2f078745103e2f530d9a9a7db90720cc2067ee4147'
require = proof.require


def without_cleanup(entry):
    result = deepcopy(entry)
    result.pop('cache_cleanup', None)
    result.pop('recording_recovery', None)
    return result


def reference(check, path):
    return {'path': proof.link(path), **check.pin(path)}


def validate(receipt_sha, status):
    require(re.fullmatch('[0-9a-f]{64}', receipt_sha or '') is not None, 'Exact receipt SHA-256 required')
    check = recording.Evidence()  # Byte/membership fences only; build_entry is never invoked.
    check.pin(proof.WORK / 'cleanup_normalizer_edits_d726_v1.py', HELPER_SHA)
    for name, digest in cleanup.HELPER_PINS.items():
        check.pin(proof.WORK / name, digest)
    directory = cleanup.DEST
    require(directory.resolve(strict=True) == directory and not directory.is_symlink(), 'Noncanonical cleanup archive')
    receipt = check.read(directory / 'receipt.json', receipt_sha)
    plan = check.read(directory / 'plan.json', receipt['plan_sha256'])
    preserved = check.read(directory / 'preservation.json', receipt['preservation_sha256'])
    targets = list(map(str, cleanup.fixed_targets()))
    require(receipt['status'] == 'COMPLETE' and plan['status'] == 'VERIFIED_PLAN'
            and preserved['status'] == 'SEALED' and receipt['removed'] == plan['targets'] == targets
            and len(targets) == len(set(targets)) == 36 and plan['helper_sha256'] == HELPER_SHA
            and plan['dependencies'] == cleanup.HELPER_PINS, 'Receipt is not the reviewed fixed cleanup')
    require(set(plan['target_identities']) == set(plan['allocated_bytes']) == set(targets)
            and all(isinstance(pair, list) and len(pair) == 2
                    and all(type(value) is int and value >= 0 for value in pair)
                    for pair in plan['target_identities'].values())
            and all(type(value) is int and value >= 0 for value in plan['allocated_bytes'].values())
            and plan['allocated_total'] == sum(plan['allocated_bytes'].values()), 'Plan allocation/identity proof differs')
    require(all(type(receipt[field]) is int for field in ('free_bytes_before', 'free_bytes_after', 'free_bytes_change'))
            and receipt['free_bytes_before'] >= 0 and receipt['free_bytes_after'] >= 0
            and receipt['free_bytes_change'] == receipt['free_bytes_after'] - receipt['free_bytes_before'],
            'Cleanup free-space arithmetic differs')
    original_entry = cleanup.recorded_entry(status)
    require(without_cleanup(original_entry) == plan['proofs']['recorded_matrix'],
            'Existing six-cell status differs from the verified cleanup plan')
    recovery = cleanup.recording_recovery()
    require(recovery == plan['proofs']['recording_recovery'], 'Recorder recovery provenance changed')
    recovery_root = cleanup.EVIDENCE / 'recorder-recovery-v2'
    require(check.tree(recovery_root) == set(cleanup.RECOVERY_PINS), 'Recovery membership changed')
    for name, digest in cleanup.RECOVERY_PINS.items():
        check.pin(recovery_root / name, digest)

    removals = {}
    expected_removals = {f'removed-{number:03d}.json' for number in range(1, 37)}
    require({path.name for path in directory.glob('removed-*.json')} == expected_removals,
            'Removal receipt set differs')
    for number, target in enumerate(targets, 1):
        path = directory / f'removed-{number:03d}.json'
        row = check.read(path)
        require(row['path'] == target and type(row['owner_directory_modes_repaired']) is int
                and row['owner_directory_modes_repaired'] >= 0 and not os.path.lexists(target),
                'Removed path was recreated or removal proof differs')
        check.absent.add(Path(target))
        removals[path.name] = check.pin(path)['sha256']

    originals = {row['relative']: row for row in plan['additional_native_evidence']}
    require(len(originals) == len(plan['additional_native_evidence']) == len(preserved['files']),
            'Archive count or duplicate path differs')
    archive_names = set()
    recovery_archives = {}
    archives_by_source = {}
    for row in preserved['files']:
        require(row['relative'] in originals, 'Unexpected or duplicate archive row')
        original = originals.pop(row['relative'])
        require(all(row[key] == value for key, value in original.items())
                and row['archive_relative'] == 'native-evidence/' + row['relative'], 'Archive provenance changed')
        source = Path(row['source'])
        require(any(source.is_relative_to(Path(target)) for target in targets)
                or source in {recovery_root / name for name in cleanup.RECOVERY_PINS}, 'Archive source is outside owned evidence')
        require(str(source) not in archives_by_source, 'Duplicate archived source')
        link = row['source_symlink_target']
        resolved = Path(row['resolved_source'])
        require(resolved.is_absolute() and '..' not in resolved.parts, 'Invalid archived resolved source')
        if link is None:
            require(resolved == source, 'Regular archived source was redirected')
        else:
            require(isinstance(link, str) and bool(link)
                    and resolved == Path(os.path.normpath(str(source.parent / link)))
                    and any(source.is_relative_to(cleanup.NAMESPACE / case / 'base')
                            and resolved.is_relative_to(cleanup.NAMESPACE / case / 'base')
                            for case in cleanup.CASES), 'Archived alias escaped owned base')
        path = proof.child(directory, row['archive_relative'])
        pin = check.pin(path, row['sha256'])
        require(pin['bytes'] == row['bytes'] and stat.S_ISREG(path.stat().st_mode)
                and type(row['original_mode']) is int and 0 <= row['original_mode'] <= 0o7777
                and stat.S_IMODE(path.stat().st_mode) == row['archive_mode'], 'Archive bytes or modes changed')
        archive_names.add(row['archive_relative'])
        archives_by_source[str(source)] = row
        if source.parent == recovery_root:
            require(row['sha256'] == cleanup.RECOVERY_PINS[source.name], 'Recovery archive differs')
            recovery_archives[source.name] = reference(check, path)
    require(not originals and set(recovery_archives) == set(cleanup.RECOVERY_PINS), 'Recovery/native archive incomplete')
    require(check.tree(directory) == archive_names | expected_removals
            | {'plan.json', 'preservation.json', 'receipt.json'}, 'Cleanup archive membership differs')

    frozen = cleanup.EVIDENCE / 'frozen'
    bundle = check.read(frozen / 'bundle-sha256.json', cleanup.BUNDLE_SHA)
    require(check.tree(frozen) == set(bundle['files']) | {'bundle-sha256.json'}, 'Frozen bundle membership changed')
    for name, digest in bundle['files'].items():
        check.pin(proof.child(frozen, name), digest)
    check.pin(frozen / 'registration.json', cleanup.REGISTRATION_SHA)
    check.pin(cleanup.EVIDENCE / 'matrix-v1.json', cleanup.MATRIX_SHA)
    require(plan['proofs']['bundle_sha256'] == cleanup.BUNDLE_SHA
            and plan['proofs']['matrix_sha256'] == cleanup.MATRIX_SHA
            and set(plan['proofs']['cases']) == set(cleanup.CASES), 'Planned cohort provenance differs')
    for field, path in (('registration', frozen / 'registration.json'), ('bundle', frozen / 'bundle-sha256.json'),
                        ('matrix', cleanup.EVIDENCE / 'matrix-v1.json'),
                        ('upstream_oracle', cleanup.EVIDENCE / 'upstream-oracle.json'),
                        ('upstream_seal_command', cleanup.EVIDENCE / 'upstream-seal-command.json')):
        require(original_entry[field] == reference(check, path), 'Recorded cohort link changed: ' + field)

    capture_files = capture_bytes = executable_files = 0
    for recorded in original_entry['cases']:
        case = recorded['case']
        root, capture = cleanup.NAMESPACE / case, cleanup.EVIDENCE / (case + '-capture')
        require(root.resolve(strict=True) == root and not root.is_symlink(), 'Retained case root changed')
        sealed = plan['proofs']['cases'][case]
        for field, path in (('capture', capture / 'capture.json'), ('assessment', capture / 'assessment.json'),
                            ('result', capture / 'run/result.json'), ('evidence', capture / 'run/evidence.json'),
                            ('command', cleanup.EVIDENCE / (case + '-command.json'))):
            require(recorded[field] == reference(check, path), 'Recorded case link changed: ' + field)
        index = check.read(capture / 'capture.json', sealed['capture_sha256'])
        assessment = check.read(capture / 'assessment.json', sealed['assessment_sha256'])
        require(index['assessment_sha256'] == sealed['assessment_sha256']
                and assessment['case'] == case and assessment['status'] == 'NORMALIZER_EDIT_CAPABILITY_PASS'
                and assessment['qualification'] == 'M3_HOLD' and assessment['performance_claim'] is False,
                'Captured outcome changed')
        require(check.tree(capture) == set(index['files']) | {'capture.json', 'assessment.json'}, 'Capture membership changed')
        for relative, row in index['files'].items():
            path = proof.child(capture, relative)
            require(check.pin(path, row['sha256'])['bytes'] == row['bytes'], 'Captured evidence changed')
            source = Path(row['source'])
            if source.is_relative_to(root):
                if any(source.is_relative_to(Path(target)) for target in targets):
                    archived = archives_by_source.get(str(source))
                    require(archived is not None and archived['sha256'] == row['sha256']
                            and archived['bytes'] == row['bytes']
                            and archived['original_mode'] == row['source_mode']
                            and archived['source_symlink_target'] == row['source_symlink_target'],
                            'Deleted captured source lacks its exact regular archive and alias metadata')
                else:
                    cleanup.source_link_metadata(source, row['source_symlink_target'], root)
                    require(check.pin(source, row['sha256'])['bytes'] == row['bytes']
                            and stat.S_IMODE(source.stat().st_mode) == row['source_mode'], 'Retained original raw evidence changed')
        require(len(index['files']) == sealed['files']
                and sum(row['bytes'] for row in index['files'].values()) == sealed['bytes']
                and recorded['artifacts'] == assessment['artifacts'] == sealed['artifacts'], 'Capture totals/artifacts differ')
        require(check.pin(root / 'result.json', sealed['result_sha256']) == check.pin(capture / 'run/result.json'),
                'Retained original result changed')
        wanted = {'run/' + phase + '/executables/' + executable
                  for phase in cleanup.PHASES for executable in ('normalize_cmd', 'schema_cmd')}
        artifacts = [artifact for phase in recorded['artifacts'].values() for artifact in phase.values()]
        require({artifact['file'] for artifact in artifacts} == wanted and len(artifacts) == 6,
                'Six preserved stage executables are required per case')
        for artifact in artifacts:
            pin = index['files'][artifact['file']]
            require(pin['sha256'] == artifact['sha256'] and pin['bytes'] == artifact['bytes'], 'Executable artifact pin changed')
        capture_files += sealed['files']
        capture_bytes += sealed['bytes']
        executable_files += len(artifacts)
    require(executable_files == 36, 'Preserved executable count differs')
    cleanup_entry = {
        'status': 'COMPLETE', 'receipt': proof.link(directory / 'receipt.json'), 'receipt_sha256': receipt_sha,
        'plan': proof.link(directory / 'plan.json'), 'plan_sha256': receipt['plan_sha256'],
        'preservation': proof.link(directory / 'preservation.json'),
        'preservation_sha256': receipt['preservation_sha256'], 'removed_directories': 36,
        'removed_receipts_sha256': removals, 'retained_capture_files': capture_files,
        'retained_capture_bytes': capture_bytes, 'retained_stage_executables': executable_files,
        'additional_archive_files': len(preserved['files']),
        'additional_archive_bytes': sum(row['bytes'] for row in preserved['files']),
        'allocated_bytes_before': plan['allocated_total'], 'filesystem_free_bytes_change': receipt['free_bytes_change'],
        'filesystem_free_bytes_after': receipt['free_bytes_after'], 'measurement': receipt['measurement'],
        'source_modes_preserved_as_metadata': True, 'archive_modes_recorded_separately': True,
        'scope': 'Only 36 private cache/output directories from the six completed toplevel edit cells. '
                 'Captures, original raw files, all 36 stage executables, source, immutable seed, binaries and '
                 'recorder-recovery provenance remain. Receipt verification uses retained bytes, not live-cache '
                 'replay; existing capability, source, binary and milestone claims are unchanged.'}
    recovery = {**recovery, 'cleanup_archives': recovery_archives}
    additions = {'cache_cleanup': cleanup_entry, 'recording_recovery': recovery}
    check.fence()
    return additions, check


def merged_status(status, additions):
    require(set(additions) == {'cache_cleanup', 'recording_recovery'}, 'Unexpected status additions')
    cleanup.recorded_entry(status)
    result = deepcopy(status)
    entry = result['post_checkpoint_prototypes'][cleanup.KEY]
    for name, value in additions.items():
        require(name not in entry or entry[name] == value, 'Existing cleanup/recovery recording differs')
        entry[name] = deepcopy(value)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--receipt-sha256', required=True)
    parser.add_argument('--record', action='store_true', help='Attach only the two verified evidence fields')
    args = parser.parse_args()
    require(__debug__ and sys.platform == 'linux', 'Ordinary Linux Python required for removed-root absence checks')
    before = proof.STATUS.read_bytes()
    status = json.loads(before)
    additions, check = validate(args.receipt_sha256, status)
    result = merged_status(status, additions)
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
    print(json.dumps({'status': 'VERIFIED_EDIT_CLEANUP_RECEIPT', 'removed_directories': 36,
                      'status_written': args.record, 'original_matrix_status': 'FINITE_TOPLEVEL_EDIT_MATRIX_PASS',
                      'milestone_status_changed': False}))


if __name__ == '__main__':
    main()
