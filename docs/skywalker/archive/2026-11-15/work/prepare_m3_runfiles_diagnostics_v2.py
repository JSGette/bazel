"""Register one fresh v2 cgo/runfiles diagnostic arm; never launch a Bazel command.

Requires an explicit committed source repository, binary record, snapshot label,
evidence destination and unused run namespace. V3 workload/oracle are pinned.
"""
import copy
import argparse
import subprocess
import datetime
import hashlib
import json
from pathlib import Path
import shutil
import sys

sys.dont_write_bytecode = True
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
PRIOR_BUNDLE_SHA = 'd48bc189f1ea089b7ff24c03aa95a60f7a71cde03b8c59e74a719e9403092eb9'
OLD_NAMESPACE = '/home/jgett/skywalker-m3-capability-20261114'
ARM = 'candidate_action_paging_zero'
FINITE_FLAGS = ('--experimental_skywalker_page_runfiles_values',
                '--experimental_skywalker_paging_budget_bytes=201326592')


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


def enable_finite_profile(prepared):
    """Only the separately registered finite profile adds these exact two build flags."""
    result = copy.deepcopy(prepared)
    argv = result['commands'][0]['argv']
    for flag in FINITE_FLAGS:
        prefix = flag.split('=', 1)[0]
        require(not any(item == prefix or item.startswith(prefix + '=') for item in argv),
                'finite runfiles option already configured')
    require(argv.count('--') == 1, 'expected one option/target separator')
    at = argv.index('--')
    argv[at:at] = FINITE_FLAGS
    result['additional_flags'].extend(FINITE_FLAGS)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--binary-record', type=Path, required=True)
    parser.add_argument('--snapshot', required=True)
    parser.add_argument('--snapshot-manifest', type=Path)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--namespace', type=Path, required=True)
    parser.add_argument('--enable-finite-runfiles', action='store_true',
                        help='Register the explicit finite pager profile and require zero rejected action values')
    parser.add_argument('--v3-bundle', type=Path,
                        default=WORK / 'results/skywalker-m3-tests/f862b1ba-v3')
    parser.add_argument('--prior-capture', type=Path,
                        default=WORK / 'results/skywalker-m3-tests/f862b1ba-v3-capture')
    args = parser.parse_args()
    require(sys.platform == 'linux', 'Linux source and evidence paths required')
    require(all(path.is_absolute() for path in
                (args.source, args.binary_record, args.evidence, args.namespace,
                 args.v3_bundle, args.prior_capture)), 'all registration paths must be absolute')
    PREVIOUS = args.v3_bundle.resolve(strict=True)
    evidence = args.evidence
    require(evidence.resolve() == evidence, 'evidence destination must be canonical')
    BUNDLE = evidence / 'frozen'
    NEW_NAMESPACE = str(args.namespace)
    binary_record = args.binary_record.resolve(strict=True)
    binary = read(binary_record)
    REVISION, BINARY_SHA = binary['revision'], binary['binary_sha256']
    source = args.source.resolve(strict=True)
    # This checkout is a Windows Git worktree: its .git pointer uses a Windows absolute path.
    # Let the owning Git implementation interpret it rather than rewriting that pointer.
    git = ['/mnt/c/Program Files/Git/cmd/git.exe', '-C',
           subprocess.check_output(['wslpath', '-w', str(source)], text=True).strip()]
    def git_identity(argument):
        return subprocess.check_output([*git, 'rev-parse', argument],
                                       text=True).strip()
    require(git_identity('HEAD') == REVISION and git_identity('HEAD^{tree}') == binary['tree'],
            'source committed identity differs from binary record')
    require(binary['snapshot'] == args.snapshot, 'binary snapshot label differs')
    commit = read(binary['commit_proof'])
    verification = read(binary['source_verification'])
    require(commit['revision'] == REVISION and commit['tree'] == binary['tree']
            and commit['snapshot'] == args.snapshot
            and commit['snapshot_manifest_sha256'] == binary['snapshot_manifest_sha256']
            and verification['revision'] == REVISION
            and verification['substantive_source_mismatches'] == [],
            'binary/source/snapshot proof binding differs')
    if args.snapshot_manifest is not None:
        require(sha(args.snapshot_manifest) == binary['snapshot_manifest_sha256'],
                'explicit snapshot manifest differs')
    prior_capture = args.prior_capture.resolve(strict=True)
    prior_output_sha = '69a08ebb024052dd62d2df5a9293c6fff2060183a9713ab6f0797d1de6299103'
    prior_capture_sha = '312c652cf54a2297faa9e3f44d049a49f7fab84caec9e1d1e266739585dd5bc5'
    require(sha(prior_capture / 'output-equality/assessment.json') == prior_output_sha
            and sha(prior_capture / 'capture.json') == prior_capture_sha,
            'retained v3 upstream proof changed')
    tool_source = Path(__file__).resolve().parent
    capture_source = tool_source / 'capture_m3_runfiles_diagnostics_v2.py'
    parser_source = tool_source / 'parse_action_payload_diagnostics_v2.py'
    tool_hashes = {path.name: sha(path) for path in (capture_source, parser_source)}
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

    require(binary['revision'] == REVISION and binary['snapshot'] == args.snapshot
            and binary['binary_sha256'] == BINARY_SHA and sha(binary['binary']) == BINARY_SHA
            and Path(binary['binary']).stat().st_size == binary['binary_bytes'],
            'executable differs from its recorded identity')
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
    prepared['diagnostic_protocol_version'] = 2
    prepared['diagnostic_scope'] = (
        'Single fresh action-paging-zero cgo/runfiles capability replay to identify rejected '
        'payload and bounded inner runfiles shapes; not codec applicability, ownership, a performance comparison or M3 completion proof')
    prepared['differences_from_v3'] = [
        'Recorded ' + args.snapshot + ' executable and revision',
        'Fresh isolated output/user, temporary, repository, repository-content and disk-cache roots',
        'No command flags, workload, environment values apart from temporary paths, or oracle changes']
    if args.enable_finite_runfiles:
        prepared = enable_finite_profile(prepared)
        prepared['diagnostic_scope'] = (
            'Fresh cgo/runfiles action-paging capability with the finite runfiles profile enabled; '
            'requires zero rejected action values and exact prior output/test semantics. '
            'Not full provider closure, whole-heap qualification, a performance comparison or M3 completion.')
        prepared['differences_from_v3'][-1] = (
            'Exactly two registered finite-runfiles activation/budget flags; workload, other flags, '
            'environment apart from temporary paths, and existing semantic oracle remain unchanged')
    prepared['prior_prepared_manifest_sha256'] = sha(PREVIOUS / (ARM + '.json'))
    command = prepared['commands'][0]
    command_for_comparison = copy.deepcopy(command)
    flags_for_comparison = list(prepared['additional_flags'])
    if args.enable_finite_runfiles:
        at = command_for_comparison['argv'].index('--')
        require(command_for_comparison['argv'][at - 2:at] == list(FINITE_FLAGS)
                and flags_for_comparison[-2:] == list(FINITE_FLAGS), 'finite profile flags differ')
        del command_for_comparison['argv'][at - 2:at]
        del flags_for_comparison[-2:]
    require(replace_strings(command_for_comparison, [(binary['binary'], previous_manifest['binary']),
                                     (NEW_NAMESPACE, OLD_NAMESPACE)]) == old_command,
            'command changed beyond executable/root substitution and declared profile')
    require(flags_for_comparison == previous_manifest['additional_flags'], 'undeclared v3 flag changes')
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
    if args.snapshot_manifest is not None:
        shutil.copyfile(args.snapshot_manifest, provenance / 'source-snapshot-manifest.json')
    shutil.copyfile(__file__, BUNDLE / Path(__file__).name)
    (BUNDLE / 'run_m3_test_capability.py').write_text(runner, encoding='utf-8')
    dump(BUNDLE / (ARM + '.json'), prepared)
    dump(BUNDLE / 'protocol.json', {
        'status': 'REGISTERED_BEFORE_EXECUTION', 'prepared_at_utc': datetime.datetime.now(
            datetime.timezone.utc).isoformat(), 'run_order': [ARM], 'namespace': NEW_NAMESPACE,
        'candidate': binary, 'binary_record_sha256': sha(binary_record),
        'source_repository': str(source), 'source_revision': REVISION, 'source_tree': binary['tree'],
        'source_scope': 'Committed repository identity plus verified binary mirror proof; no live source is used as workload/oracle',
        'capture_tool_source_sha256': tool_hashes,
        'previous_bundle_sha256': PRIOR_BUNDLE_SHA,
        'previous_prepared_manifest_sha256': sha(PREVIOUS / (ARM + '.json')),
        'runner_original_sha256': previous_hashes['run_m3_test_capability.py'],
        'runner_adaptation': 'Fresh namespace and disable Python bytecode writes only',
        'oracle_sha256': previous_hashes['skywalker/scripts/skywalker/m3_test_capability.py'],
        'command_equivalence': 'Exact v3 command/environment after reversing executable/root substitution and declared finite-profile flags',
        'finite_runfiles_profile': {
            'enabled': args.enable_finite_runfiles,
            'flags': list(FINITE_FLAGS) if args.enable_finite_runfiles else [],
            'expected_retained_pages': 2 if args.enable_finite_runfiles else None,
            'maximum_pages': 16, 'maximum_partitions': 256, 'authority_bytes': 2 << 20,
            'root_budget_bytes': 192 << 20,
            'scope': 'Finite same-runtime action-value paging; no disk-graph transport or whole-heap claim'},
        'timeout_seconds': 900, 'sampling_interval_seconds': 0.5,
        'scope': prepared['diagnostic_scope'], 'performance_claim': False, 'qualification': 'M3_HOLD',
        'cache_state': prepared['cache_state'], 'os_cache': prepared['os_cache'],
        'resource_scope': prepared['resource_scope'],
        'run_admission': 'Parent schedules only after other native/workload jobs are idle; runner rechecks source, binary, free space and absent output roots',
        'diagnostics': {
            'prefix': 'SkyWalker action-payload rejection ', 'record_limit': 64,
            'shared_outer_inner_samples_per_record_limit': 8, 'record_character_limit': 4096,
            'protocol_version': 2, 'inner_cache_union_check': 'not_performed',
            'summary_required': True, 'omitted_count_must_be_reported': True,
            'prior_unsupported_observations': 7,
            'prior_count_is_not_a_pass_condition': True,
            'interpretation': 'Bounded class/identity observations; no payload dump, physical-I/O claim, or unsupported-family closure claim'},
        'pending': read(PREVIOUS / 'protocol.json')['pending'] + (
            ['Complete non-action provider closure and runfiles shapes outside the finite profile',
             'All runfiles file-content/identity observations beyond this native test and seven-output oracle',
             'Whole-heap and independent durable-publication timing qualification']
            if args.enable_finite_runfiles else [
                'Exact cross-arm output identity and runfiles file-content coverage',
                'Unsupported payload registration closure; this run only locates rejected classes/inner shapes',
                'Runfiles codec activation and cross-value lifetime/reclamation remain unproven'])})
    hashes = {path.relative_to(BUNDLE).as_posix(): sha(path)
              for path in sorted(BUNDLE.rglob('*')) if path.is_file()}
    dump(BUNDLE / 'bundle-sha256.json', hashes)
    require(all(sha(BUNDLE / name) == digest for name, digest in hashes.items()),
            'new frozen bundle changed during preparation')
    capture_tool = evidence / 'capture-tool'
    capture_tool.mkdir()
    for path in (capture_source, parser_source):
        require(sha(path) == tool_hashes[path.name], 'capture source changed during preparation')
        shutil.copyfile(path, capture_tool / path.name)
        require(sha(capture_tool / path.name) == tool_hashes[path.name], 'capture copy differs')
    dump(capture_tool / 'capture-config.json', {
        'version': 3 if args.enable_finite_runfiles else 2,
        'evidence': str(evidence), 'bundle': str(BUNDLE),
        'bundle_sha256': sha(BUNDLE / 'bundle-sha256.json'), 'prior_capture': str(prior_capture),
        'prior_output_sha256': prior_output_sha, 'prior_capture_sha256': prior_capture_sha})
    members = {path.name: sha(path) for path in sorted(capture_tool.iterdir()) if path.is_file()}
    dump(capture_tool / 'capture-tool-sha256.json', {
        'script': capture_source.name, 'sha256': members[capture_source.name], 'members': members})
    require(not namespace.exists(), 'preparation must not create or execute a workload root')
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'bundle': str(BUNDLE),
                      'bundle_sha256': sha(BUNDLE / 'bundle-sha256.json'), 'namespace': NEW_NAMESPACE,
                      'manifest': str(BUNDLE / (ARM + '.json')), 'files': len(hashes),
                      'capture_tool': str(capture_tool / capture_source.name),
                      'capture_tool_manifest_sha256': sha(capture_tool / 'capture-tool-sha256.json')}))


if __name__ == '__main__':
    main()
