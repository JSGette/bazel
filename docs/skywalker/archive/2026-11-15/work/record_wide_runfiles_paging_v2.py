"""Extend the unchanged v1 replay with the preserved prelaunch mount-recovery receipt."""
import record_wide_runfiles_paging_v1 as original
import prepare_wide_runfiles_paging_v1 as prep

base_build_entry = original.build_entry


def validate_recovery(receipt, bundle, registration, command):
    prep.require(receipt['status'] == 'PRELAUNCH_MOUNT_RECOVERY_VERIFIED'
                 and receipt['bundle_sha256'] == bundle
                 and receipt['namespace'] == registration['namespace']
                 and receipt['source_inventory_sha256'] == command['inventory_sha256'],
                 'prelaunch recovery binding differs')
    prep.require(all(receipt[field] is True for field in (
        'source_snapshot_reverified', 'namespace_still_absent', 'resource_admission_still_absent',
        'registered_result_still_absent', 'frozen_bundle_unchanged'))
        and receipt['native_workload_started_on_failed_attempt'] is False
        and receipt['performance_claim'] is False and receipt['qualification'] == 'M3_HOLD',
        'prelaunch recovery scope differs')


def build_entry(name):
    entry = base_build_entry(name)
    evidence = prep.WORK / 'results/skywalker-m3-wide-three' / name
    frozen = evidence / 'frozen'
    path = evidence / 'prelaunch-mount-recovery.json'
    receipt = prep.read(path)
    registration = prep.read(frozen / 'registration.json')
    command = prep.read(frozen / (prep.ARM + '-prepared.json'))['commands'][0]
    validate_recovery(receipt, entry['bundle_sha256'], registration, command)
    prep.require(prep.sha(prep.WORK / 'restore_runtime_20261114.sh') == receipt['restore_script_sha256'],
                 'verified restoration helper changed')
    entry['prelaunch_mount_recovery'] = {
        'receipt': '../work/results/skywalker-m3-wide-three/' + name + '/' + path.name,
        'receipt_sha256': prep.sha(path), 'observation': receipt['observed_failure'],
        'native_workload_started_on_failed_attempt': False,
        'scope': 'Registration/source guards failed before resource admission; the same unchanged '
                 'frozen registration was started only after mount recovery and inventory replay.'}
    entry['recovery_recorder_sha256'] = prep.sha(__file__)
    return entry


if __name__ == '__main__':
    original.build_entry = build_entry
    original.main()
