"""Freeze one fresh cgo/runfiles diagnostic arm; never launch a Bazel command."""
import copy
import datetime
import hashlib
import json
from pathlib import Path
import shutil
import sys

sys.dont_write_bytecode = True
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
PREVIOUS = WORK / 'results/skywalker-m3-tests/f862b1ba-v3'
BUNDLE = WORK / 'results/skywalker-m3-tests/289f7ffe-diagnostics-v1/frozen'
PRIOR_BUNDLE_SHA = 'd48bc189f1ea089b7ff24c03aa95a60f7a71cde03b8c59e74a719e9403092eb9'
REVISION = '289f7ffe74ddf8405e0b9ca051f939341660e9c8'
BINARY_SHA = 'e641c2568da6ed9ce97d7efc4677671027fa146ea1da0b3e529bc54e8f2d8e18'
OLD_NAMESPACE = '/home/jgett/skywalker-m3-capability-20261114'
NEW_NAMESPACE = '/home/jgett/skywalker-m3-diagnostics-289f7ffe-20261114'
ARM = 'candidate_action_paging_zero'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(Path(path).read_text(encoding='utf-8'))


def dump(path, value):
    with Path(path).open('x', encoding='utf-8') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')


def replace_strings(value, replacements):
    if isinstance(value, str):
        for before, after in replacements:
            value = value.replace(before, after)
        return value
    if isinstance(value, list):
        return [replace_strings(item, replacements) for item in value]
    if isinstance(value, dict):
        return {key: replace_strings(item, replacements) for key, item in value.items()}
    return value


def main():
    require(sys.platform == 'linux', 'Linux source and evidence paths required')
    require(not BUNDLE.parent.exists(), 'diagnostic evidence directory must be unused')
    namespace = Path(NEW_NAMESPACE)
    require(not namespace.exists() and namespace.resolve() == namespace,
            'diagnostic namespace must be fresh and canonical')
    require(namespace.parent.resolve(strict=True) == namespace.parent,
            'diagnostic parent must be canonical')
    require(shutil.disk_usage(namespace.parent).free >= 35 * 1024**3,
            'same v3 runner free-space guard requires 35 GiB')
    require(sha(PREVIOUS / 'bundle-sha256.json') == PRIOR_BUNDLE_SHA,
            'frozen v3 bundle index changed')
    previous_hashes = read(PREVIOUS / 'bundle-sha256.json')
    for name, digest in previous_hashes.items():
        path = PREVIOUS / name
        require(not Path(name).is_absolute() and '..' not in Path(name).parts
                and path.resolve().is_relative_to(PREVIOUS.resolve()) and sha(path) == digest,
                'frozen v3 member changed: ' + name)
    previous_manifest = read(PREVIOUS / (ARM + '.json'))
    require(previous_manifest['capability_configuration_version'] == 3
            and previous_manifest['status'] == 'PREPARED_NOT_EXECUTED'
            and len(previous_manifest['commands']) == 1,
            'unexpected v3 capability registration')

    binary_record = WORK / 'results/skywalker-paging/paging164-binary.json'
    binary = read(binary_record)
    require(binary['revision'] == REVISION and binary['snapshot'] == 'paging164'
            and binary['binary_sha256'] == BINARY_SHA and sha(binary['binary']) == BINARY_SHA
            and Path(binary['binary']).stat().st_size == binary['binary_bytes'],
            'paging164 executable differs from its recorded identity')
    for field in ('build_log', 'commit_proof', 'source_verification'):
        require(sha(binary[field]) == binary[field + '_sha256'],
                'binary provenance changed: ' + field)

    # Import only the prior immutable implementation; never consult current source for the oracle.
    sys.path.insert(0, str(PREVIOUS / 'skywalker/scripts/skywalker'))
    import workload_commands
    old_command = previous_manifest['commands'][0]
    workload_commands.verify_snapshot({
        'snapshot': old_command['cwd'], 'readonly': True,
        'inventory': old_command['inventory'], 'inventory_sha256': old_command['inventory_sha256']})
    for name, digest in previous_manifest['fixture_source_sha256'].items():
        require(sha(Path(old_command['cwd']) / name) == digest, 'fixture changed: ' + name)

    prepared = replace_strings(copy.deepcopy(previous_manifest), [
        (previous_manifest['binary'], binary['binary']), (OLD_NAMESPACE, NEW_NAMESPACE)])
    prepared['binary_sha256'] = BINARY_SHA
    prepared['candidate_revision'] = REVISION
    prepared['diagnostic_protocol_version'] = 1
    prepared['diagnostic_scope'] = (
        'Single fresh action-paging-zero cgo/runfiles capability replay to identify rejected '
        'payload classes; not a performance comparison or M3 completion proof')
    prepared['differences_from_v3'] = [
        'Recorded paging164 executable and revision',
        'Fresh isolated output/user, temporary, repository, repository-content and disk-cache roots',
        'No command flags, workload, environment values apart from temporary paths, or oracle changes']
    prepared['prior_prepared_manifest_sha256'] = sha(PREVIOUS / (ARM + '.json'))
    command = prepared['commands'][0]
    require(replace_strings(command, [(binary['binary'], previous_manifest['binary']),
                                     (NEW_NAMESPACE, OLD_NAMESPACE)]) == old_command,
            'command changed beyond executable and root substitution')
    require(prepared['additional_flags'] == previous_manifest['additional_flags'],
            'v3 flags changed')
    root = Path(command['create_new_directories'][0]).parent
    require(root == namespace / ARM / 'rules_go_cgo_runfiles_test' and not root.exists(),
            'unexpected diagnostic root')
    for option, suffix in [('output_user_root', 'user'), ('output_base', 'base'),
                           ('repository_cache', 'repo-cache'), ('repo_contents_cache', 'repo-contents'),
                           ('disk_cache', 'disk-cache')]:
        require([item for item in command['argv'] if item.startswith('--' + option + '=')]
                == ['--' + option + '=' + str(root / suffix)], 'cache root differs: ' + option)

    runner = (PREVIOUS / 'run_m3_test_capability.py').read_text(encoding='utf-8')
    require(runner.count(OLD_NAMESPACE) == 1, 'frozen runner namespace anchor changed')
    runner = runner.replace(OLD_NAMESPACE, NEW_NAMESPACE)
    require(runner.count('import sys\n') == 1, 'frozen runner import anchor changed')
    runner = runner.replace('import sys\n', 'import sys\nsys.dont_write_bytecode = True\n')
    require(runner.replace(NEW_NAMESPACE, OLD_NAMESPACE).replace(
        'sys.dont_write_bytecode = True\n', '')
        == (PREVIOUS / 'run_m3_test_capability.py').read_text(encoding='utf-8'),
        'runner changed beyond namespace and bytecode-write guard')

    # All verification precedes creation. No run roots, caches, servers or workload outputs exist.
    BUNDLE.mkdir(parents=True, exist_ok=False)
    for name in previous_hashes:
        if name.startswith('skywalker/'):
            destination = BUNDLE / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(PREVIOUS / name, destination)
            require(sha(destination) == previous_hashes[name], 'frozen module copy differs: ' + name)
    provenance = BUNDLE / 'provenance'
    provenance.mkdir()
    for name in ('bundle-sha256.json', ARM + '.json', 'candidate-binary.json',
                 'protocol.json', 'run_m3_test_capability.py'):
        shutil.copyfile(PREVIOUS / name, provenance / ('v3-' + name))
    for field in ('build_log', 'commit_proof', 'source_verification'):
        shutil.copyfile(binary[field], provenance / Path(binary[field]).name)
    shutil.copyfile(binary_record, BUNDLE / 'candidate-binary.json')
    shutil.copyfile(__file__, BUNDLE / Path(__file__).name)
    (BUNDLE / 'run_m3_test_capability.py').write_text(runner, encoding='utf-8')
    dump(BUNDLE / (ARM + '.json'), prepared)
    dump(BUNDLE / 'protocol.json', {
        'status': 'REGISTERED_BEFORE_EXECUTION', 'prepared_at_utc': datetime.datetime.now(
            datetime.timezone.utc).isoformat(), 'run_order': [ARM], 'namespace': NEW_NAMESPACE,
        'candidate': binary, 'binary_record_sha256': sha(binary_record),
        'previous_bundle_sha256': PRIOR_BUNDLE_SHA,
        'previous_prepared_manifest_sha256': sha(PREVIOUS / (ARM + '.json')),
        'runner_original_sha256': previous_hashes['run_m3_test_capability.py'],
        'runner_adaptation': 'Fresh namespace and disable Python bytecode writes only',
        'oracle_sha256': previous_hashes['skywalker/scripts/skywalker/m3_test_capability.py'],
        'command_equivalence': 'Exact v3 command/environment after reversing executable and root substitution',
        'timeout_seconds': 900, 'sampling_interval_seconds': 0.5,
        'scope': prepared['diagnostic_scope'], 'performance_claim': False, 'qualification': 'M3_HOLD',
        'cache_state': prepared['cache_state'], 'os_cache': prepared['os_cache'],
        'resource_scope': prepared['resource_scope'],
        'run_admission': 'Parent schedules only after other native/workload jobs are idle; runner rechecks source, binary, free space and absent output roots',
        'diagnostics': {
            'prefix': 'SkyWalker action-payload rejection ', 'record_limit': 64,
            'sample_pairs_per_record_limit': 8, 'record_character_limit': 4096,
            'summary_required': True, 'omitted_count_must_be_reported': True,
            'prior_unsupported_observations': 7,
            'prior_count_is_not_a_pass_condition': True,
            'interpretation': 'Bounded class/identity observations; no payload dump, physical-I/O claim, or unsupported-family closure claim'},
        'pending': read(PREVIOUS / 'protocol.json')['pending'] + [
            'Exact cross-arm output identity and runfiles file-content coverage',
            'Unsupported payload registration closure; this run only locates rejected classes']})
    hashes = {path.relative_to(BUNDLE).as_posix(): sha(path)
              for path in sorted(BUNDLE.rglob('*')) if path.is_file()}
    dump(BUNDLE / 'bundle-sha256.json', hashes)
    require(all(sha(BUNDLE / name) == digest for name, digest in hashes.items()),
            'new frozen bundle changed during preparation')
    require(not namespace.exists(), 'preparation must not create or execute a workload root')
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'bundle': str(BUNDLE),
                      'bundle_sha256': sha(BUNDLE / 'bundle-sha256.json'), 'namespace': NEW_NAMESPACE,
                      'manifest': str(BUNDLE / (ARM + '.json')), 'files': len(hashes)}))


if __name__ == '__main__':
    main()
