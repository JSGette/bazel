"""Preserve newcomer evidence and replay cache, first-build, action and output oracles."""
import argparse
import hashlib
from pathlib import Path
import stat
import types

import capture_normalizer_f862_v3 as common


def capture(evidence, bundle_sha, case):
    evidence = evidence.resolve(strict=True)
    work = Path(__file__).resolve().parent
    common.require(evidence.is_relative_to(work / 'results/skywalker-m3-normalizer-newcomer'),
                   'Evidence outside newcomer results')
    frozen = evidence / 'frozen'
    common.verify_bundle(frozen, bundle_sha)
    runtime = frozen / 'm3_normalizer_newcomer.py'
    newcomer = types.ModuleType('frozen_newcomer')
    newcomer.__file__ = str(runtime)
    exec(compile(runtime.read_bytes(), str(runtime), 'exec'), newcomer.__dict__)
    read = newcomer.read
    r, h = newcomer.reuse(), newcomer.helpers()
    manifest_path = frozen / 'registration.json'
    manifest = read(manifest_path)
    newcomer.verify_runtime(manifest)
    common.require(case in manifest['cases'] == list(newcomer.CASES), 'Unknown case matrix')
    root = Path(manifest['namespace']) / case
    common.require(root.resolve(strict=True) == root and root.is_relative_to('/home/jgett'), 'Unsafe case root')
    roles = {name: root / name for name in ('donor', 'newcomer')}
    for role in roles.values():
        common.require_stopped(role)
    arm, mode = newcomer.split_case(case)
    seed = Path(manifest['seed_bundle']['path'])
    r.verify_bundle(seed, manifest['seed_bundle']['sha256'])
    proof = read(seed / 'provenance/seed-proof.json')
    artifact = proof['artifact']
    original = read(seed / 'provenance/upstream-cold-prepared.json')
    binary = original['binary'] if arm == 'upstream' else manifest['candidate']['binary']
    binary_sha = original['binary_sha256'] if arm == 'upstream' else manifest['candidate']['binary_sha256']
    common.require(common.sha(binary) == binary_sha, 'Binary changed')
    commands = {phase: newcomer.phase_command(original['commands'][0], root, arm,
        'toplevel' if phase == 'late-retrieval' else mode, phase, binary)
        for phase in ('donor', 'newcomer', 'late-retrieval')}
    result = read(root / 'result.json')
    run_manifest = read(root / 'manifest.json')
    common.require(result['case'] == run_manifest['case'] == case
                   and run_manifest['registration'] == manifest
                   and run_manifest['registration_identity'] == {
                       'path': str(manifest_path), 'sha256': common.sha(manifest_path)}
                   and run_manifest['commands'] == commands
                   and run_manifest['shared_cache'] == str(root / 'shared-disk-cache'), 'Registration binding differs')
    allowed = r.seed_actions(seed / 'provenance/seed/execution.json')
    seed_internal = r.build_metrics(seed / 'provenance/seed/bep.jsonl')['actions']
    passed = result['status'] == 'NORMALIZER_NEWCOMER_CAPABILITY_PASS'
    replayed, identities, observations = {}, {}, {}
    if passed:
        common.require(result['checks_passed'] and result['provenance_and_shutdown_passed']
                       and not result['cleanup_or_provenance_errors'], 'Inconsistent passing result')
        phases = ('donor', 'newcomer', 'late-retrieval') if mode == 'minimal' else ('donor', 'newcomer')
        common.require(set(result['phases']) == set(phases), 'Phase set differs')
        for phase in phases:
            role = roles['donor' if phase == 'donor' else 'newcomer']
            phase_name = 'preparation' if phase == 'donor' else 'measured' if phase == 'newcomer' else phase
            directory = role / phase_name
            late = phase == 'late-retrieval'
            phase_mode = 'toplevel' if late else mode
            native = read(directory / 'native-result.json')
            common.require(native['argv'] == commands[phase]['argv'], 'Executed command differs')
            identities[phase] = r.server_identity(native, role / 'base')
            actions = r.reuse_actions(directory / 'execution.json', allowed, empty=late, complete=not late)
            metrics = r.build_metrics(directory / 'bep.jsonl')
            permitted = {'BazelWorkspaceStatusAction': 1} if late else seed_internal
            common.require(all(name in permitted and count <= permitted[name]
                               for name, count in metrics['actions'].items()), 'Unexpected logical actions')
            activation = h.m3_normalizer_warm.activation_evidence(directory, arm)
            recorded = result['phases'][phase]
            common.require(recorded['actions'] == actions and recorded['metrics'] == metrics
                           and recorded['activation'] == activation, 'Recorded phase replay differs')
            if not late:
                boundary = read(root / (phase + '-before-invoke.json'))
                common.require(boundary['absent'] == {'base': True, 'user': True, 'disk-cache': True}
                               and boundary['foreign_servers'] == [] and boundary['server'] is None
                               and boundary['no_preparation_invocation'] is True
                               and boundary['output_base'] == str(role / 'base')
                               and type(boundary['minimum_start_ticks']) is int and boundary['minimum_start_ticks'] > 0
                               and type(boundary['clock_ticks_per_second']) is int and boundary['clock_ticks_per_second'] > 0,
                               'First-build boundary differs')
                newcomer.check_fresh_process(boundary, identities[phase], metrics)
            observation = read(directory / 'physical-artifact-observation.json')
            materialization = read(directory / 'materialization-oracle.json')
            expected_path = str(h.m3_normalizer_warm.artifact_path(role, artifact))
            common.require(recorded['output'] == materialization and materialization['observation'] == observation
                           and materialization['mode'] == phase_mode and observation['path'] == expected_path,
                           'Historical output observation binding differs')
            common.require(observation['present'] is (phase_mode == 'toplevel'), 'Materialization contradicts mode')
            if phase_mode == 'minimal':
                common.require(observation['kind'] == 'absent'
                               and observation['logical_bytes'] == observation['allocated_bytes'] == 0,
                               'Minimal output was materialized before retrieval')
            else:
                common.require(observation['kind'] == 'regular'
                               and observation['logical_bytes'] == artifact['logical_bytes'], 'Wrong output shape')
            bep = h.benchmark.bep_result(directory / 'bep.jsonl', [h.m3_normalizer.LABEL], [h.m3_normalizer.LABEL])
            closure = h.m3_normalizer_warm.bep_artifact(directory / 'bep.jsonl', artifact)
            producers = h.m3_normalizer_warm.producer_evidence(directory / 'execution.json', artifact, require_link=not late)
            common.require(bep['complete'] and bep['success'] and materialization['bep'] == bep
                           and materialization['default_output'] == closure and materialization['execution'] == producers,
                           'BEP/action output replay differs')
            replayed[phase] = {'actions': actions, 'metrics': metrics, 'activation': activation}
            observations[phase] = observation
        newcomer.check_attachment(identities['donor'], identities['newcomer'],
                                 replayed['donor']['metrics'], replayed['newcomer']['metrics'])
        if mode == 'minimal':
            newcomer.check_retrieval(identities['newcomer'], identities['late-retrieval'],
                                    replayed['newcomer']['metrics'], replayed['late-retrieval']['metrics'])
        donor_allowed = r.seed_actions(roles['donor'] / 'preparation/execution.json')
        common.require(donor_allowed == allowed and read(root / 'donor-action-bindings.json') == newcomer.bindings(allowed),
                       'Donor action bindings differ from seed')
        seal = read(root / 'shared-cache-seal.json')
        common.require(seal['identity']['path'] == str(root / 'shared-disk-cache')
                       and seal['inventory'] == str(root / 'shared-cache-before-newcomer.jsonl')
                       and read(root / 'shared-cache-before-donor.json') == seal['identity'], 'Shared cache namespace changed')
        newcomer.verify_seal(seal)
        inventory_rows = list(r.helpers().m3_normalizer_warm.records(seal['inventory']))
        files = [row for row in inventory_rows if row['kind'] == 'file']
        common.require(seal['files'] == len(files)
                       and seal['logical_bytes'] == sum(row['logical_bytes'] for row in files), 'Shared cache totals differ')
        attachment = read(root / 'attachment.json')
        common.require(result['attachment'] == attachment and attachment['status'] == 'PASS'
                       and attachment['donor_process'] == list(identities['donor'])
                       and attachment['newcomer_process'] == list(identities['newcomer'])
                       and attachment['donor_output_base'] == str(roles['donor'] / 'base')
                       and attachment['newcomer_output_base'] == str(roles['newcomer'] / 'base')
                       and attachment['shared_cache'] == seal and attachment['newcomer_preparation_invocations'] == 0
                       and type(attachment['newcomer_preparation_invocations']) is int
                       and attachment['donor_bindings_sha256'] == common.sha(root / 'donor-action-bindings.json')
                       and attachment['newcomer_boundary_sha256'] == common.sha(root / 'newcomer-before-invoke.json'),
                       'Attachment proof differs')
        common.require(set(result['shutdown']) == {'donor', 'newcomer'}, 'Missing role shutdown')
        for role_name, phase in (('donor', 'shutdown'), ('newcomer', 'final-shutdown')):
            directory = roles[role_name] / phase
            native, boundary = read(directory / 'native-result.json'), read(directory / 'daemon-boundary.json')
            common.require(result['shutdown'][role_name] == native and native['returncode'] == 0
                           and not native['timed_out'] and not native.get('accounting_errors')
                           and native['argv'] == commands[role_name]['shutdown_argv'] and boundary['old_identity_gone']
                           and (boundary['server'] is None or boundary['server'].get('status') == 'stale'),
                           'Owned daemon shutdown differs')
        source_command = original['commands'][0]
        inventory_bytes = Path(source_command['inventory']).read_bytes()
        common.require(hashlib.sha256(inventory_bytes).hexdigest() == source_command['inventory_sha256'],
                       'Registered source inventory digest changed')
        expected_sources = {}
        # Match workload_commands.verify_snapshot's archived readonly transformation. This binds
        # historical observations without claiming a new scan of the source tree at capture time.
        for name, row in r.loads(inventory_bytes).items():
            common.require(row['kind'] in ('file', 'directory', 'symlink'), 'Unknown registered source kind')
            expected = {'kind': row['kind'], 'mode': row['mode_before_readonly']}
            if row['kind'] == 'symlink':
                expected['target'] = row['target']
            else:
                expected['mode'] &= ~0o222
                if row['kind'] == 'file':
                    expected.update(size=row['bytes'], sha256=row['sha256'])
            expected_sources[name] = expected
        common.require(read(root / 'sources-before.json') == read(root / 'sources-after.json') == expected_sources,
                       'Source inventory changed or differs from registered readonly inventory')
        behavior_root = roles['newcomer'] / 'normalizer-behavior'
        behavior = read(behavior_root / 'result.json')
        executable = h.m3_normalizer_warm.artifact_path(roles['newcomer'], artifact)
        common.require(behavior == result['behavior'] and behavior['status'] == 'PASS'
                       and behavior['argv'] == [str(executable), '--json', '--outdir', str(behavior_root / 'output'),
                                               str(behavior_root / 'switch.yaml')]
                       and (behavior_root / 'switch.yaml').read_bytes() == h.m3_normalizer.INPUT,
                       'Behavior command/input binding differs')
        actual = h.m3_normalizer.validate_output(behavior_root / 'output', behavior['returncode'])
        expected = read(seed / 'provenance/seed/normalizer-behavior/result.json')
        common.require(actual == behavior['output'] == expected['output']
                       and common.sha(behavior_root / 'output/switch.json') == behavior['output_sha256'] == expected['output_sha256'],
                       'Behavior bytes differ')
    directories = ('donor/preparation', 'donor/shutdown', 'donor/final-shutdown', 'newcomer/measured',
                   'newcomer/late-retrieval', 'newcomer/final-shutdown', 'newcomer/normalizer-behavior')
    files = common.run_files(root, directories)
    for role_name, role in roles.items():
        for name in ('base/server/jvm.out', 'base/java.log', 'base/failure_detail.rawproto', 'base/blaze_oomed'):
            path = role / name
            if path.is_file():
                common.require(path.resolve().is_relative_to(role), 'Native log escapes role')
                files.append((path, Path('run') / role_name / name))
    for source in (manifest_path, frozen / 'bundle-sha256.json', frozen / 'candidate-binary.json',
                   frozen / 'preparation.json', seed / 'provenance/seed-proof.json'):
        files.append((source, Path('registration') / source.name))
    artifacts = {}
    for role_name, role in roles.items():
        executable = h.m3_normalizer_warm.artifact_path(role, artifact)
        if executable.exists():
            common.require(executable.resolve().is_relative_to(role / 'base')
                           and stat.S_ISREG(executable.lstat().st_mode), 'Unsafe executable')
            artifacts[role_name] = {'bytes': executable.stat().st_size, 'sha256': common.sha(executable)}
            if passed:
                common.require(artifacts[role_name] == {'bytes': artifact['logical_bytes'], 'sha256': artifact['sha256']},
                               'Final executable differs')
            files.append((executable, Path('executables') / role_name / 'normalize_cmd'))
    common.require(not passed or 'newcomer' in artifacts, 'Passed case lost newcomer executable')
    assessment = {'case': case, 'arm': arm, 'mode': mode, 'status': result['status'],
        'replayed_phases': replayed, 'daemon_identities': identities, 'physical_observations': observations,
        'artifacts': artifacts, 'attachment': result.get('attachment'), 'error': result.get('error'),
        'cleanup_or_provenance_errors': result.get('cleanup_or_provenance_errors'),
        'scope': 'Fresh first-build attachment to the exact completed donor action cache; no semantic graph, '
                 'live-task sharing, full output-closure byte, heap or performance qualification'}
    for role in roles.values():
        common.require_stopped(role)
    common.preserve(evidence / (case + '-capture'), files, assessment,
        [Path(__file__).resolve(), Path(common.__file__).resolve()], frozen, bundle_sha, roles['newcomer'])
    common.require_stopped(roles['donor'])


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path)
    parser.add_argument('--bundle-sha256', required=True)
    parser.add_argument('--case', required=True)
    args = parser.parse_args()
    capture(args.evidence, args.bundle_sha256, args.case)
