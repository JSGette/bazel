"""Preserve a finished reuse case and replay its action, output and daemon evidence."""
import argparse
from pathlib import Path
import stat
import sys
import types

import capture_normalizer_f862_v3 as common


def capture(evidence, bundle_sha, case):
    evidence = evidence.resolve(strict=True)
    work = Path(__file__).resolve().parent
    common.require(evidence.is_relative_to(work / 'results/skywalker-m3-normalizer-reuse'),
                   'evidence is outside the reuse results directory')
    frozen = evidence / 'frozen'
    common.verify_bundle(frozen, bundle_sha)
    runtime = frozen / 'm3_normalizer_reuse.py'
    reuse = types.ModuleType('frozen_reuse')
    reuse.__file__ = str(runtime)
    exec(compile(runtime.read_bytes(), str(runtime), 'exec'), reuse.__dict__)
    manifest_path = frozen / 'registration.json'
    manifest = common.read(manifest_path)
    reuse.verify_runtime(manifest)
    common.require(case in manifest['cases'] == list(reuse.CASES), 'unknown case matrix')
    root = Path(manifest['namespace']) / case
    common.require(root.resolve(strict=True) == root and root.is_relative_to('/home/jgett'),
                   'noncanonical run root')
    result = common.read(root / 'result.json')
    run_manifest = common.read(root / 'manifest.json')
    common.require(result['case'] == run_manifest['case'] == case
                   and run_manifest['registration'] == manifest
                   and run_manifest['registration_identity'] == {
                       'path': str(manifest_path), 'sha256': common.sha(manifest_path)},
                   'case manifest is not bound to registration')
    common.require_stopped(root)
    state, arm, mode = reuse.split_case(case)
    seed = Path(manifest['seed_bundle']['path'])
    reuse.verify_bundle(seed, manifest['seed_bundle']['sha256'])
    proof = common.read(seed / 'provenance/seed-proof.json')
    artifact = proof['artifact']
    h = reuse.helpers()
    original = common.read(seed / 'provenance/upstream-cold-prepared.json')
    binary = original['binary'] if arm == 'upstream' else manifest['candidate']['binary']
    commands = {phase: reuse.phase_command(original['commands'][0], root, arm,
        'toplevel' if phase == 'late-retrieval' else mode, phase, binary)
        for phase in ('preparation', 'measured', 'late-retrieval')}
    common.require(run_manifest['commands'] == commands, 'registered phase commands differ')
    expected_artifact_path = str(h.m3_normalizer_warm.artifact_path(root, artifact))
    allowed = reuse.seed_actions(seed / 'provenance/seed/execution.json')
    seed_internal = reuse.build_metrics(seed / 'provenance/seed/bep.jsonl')['actions']
    passed = result['status'] == 'NORMALIZER_REUSE_CAPABILITY_PASS'
    replayed, identities, observations = {}, {}, {}
    if passed:
        common.require(result['checks_passed'] and result['provenance_and_shutdown_passed'],
                       'inconsistent passing result')
        phases = ('preparation', 'measured', 'late-retrieval') if mode == 'minimal' else ('preparation', 'measured')
        common.require(set(result['phases']) == set(phases), 'incomplete phase set')
        for phase in phases:
            directory = root / phase
            kind = state if phase == 'measured' else phase
            phase_mode = 'toplevel' if phase == 'late-retrieval' else mode
            recorded = result['phases'][phase]
            native = common.read(directory / 'native-result.json')
            common.require(native['argv'] == commands[phase]['argv'], 'executed command differs')
            identities[phase] = reuse.server_identity(native, root / 'base')
            actions = reuse.reuse_actions(directory / 'execution.json', allowed,
                empty=kind in ('resident_noop', 'late-retrieval'), complete=kind == 'preparation')
            metrics = reuse.build_metrics(directory / 'bep.jsonl')
            permitted = {'BazelWorkspaceStatusAction': 1} if kind in ('resident_noop', 'late-retrieval') else seed_internal
            common.require(all(name in permitted and count <= permitted[name]
                               for name, count in metrics['actions'].items()), 'unexpected logical actions')
            activation = h.m3_normalizer_warm.activation_evidence(directory, arm)
            common.require(recorded['actions'] == actions and recorded['metrics'] == metrics
                           and recorded['activation'] == activation, 'recorded phase replay differs')
            observation = common.read(directory / 'physical-artifact-observation.json')
            materialization = common.read(directory / 'materialization-oracle.json')
            common.require(recorded['output'] == materialization
                           and materialization['observation'] == observation
                           and materialization['mode'] == phase_mode, 'historical observation binding differs')
            common.require(observation['present'] is (phase_mode == 'toplevel'),
                           'historical materialization contradicts mode')
            common.require(observation['path'] == expected_artifact_path, 'observed artifact path differs')
            if phase_mode == 'toplevel':
                common.require(observation['kind'] == 'regular'
                               and observation['logical_bytes'] == artifact['logical_bytes'], 'wrong output shape')
            else:
                common.require(observation['kind'] == 'absent'
                               and observation['logical_bytes'] == observation['allocated_bytes'] == 0,
                               'minimal observation contains materialized bytes')
            bep = h.benchmark.bep_result(directory / 'bep.jsonl', [h.m3_normalizer.LABEL], [h.m3_normalizer.LABEL])
            closure = h.m3_normalizer_warm.bep_artifact(directory / 'bep.jsonl', artifact)
            producers = h.m3_normalizer_warm.producer_evidence(directory / 'execution.json', artifact,
                                                            require_link=phase == 'preparation')
            common.require(bep['complete'] and bep['success'] and materialization['bep'] == bep
                           and materialization['default_output'] == closure
                           and materialization['execution'] == producers, 'output/event replay differs')
            observations[phase] = observation
            replayed[phase] = {'actions': actions, 'metrics': metrics, 'activation': activation}
        reuse.check_transition(state, identities['preparation'], identities['measured'],
            replayed['preparation']['metrics'], replayed['measured']['metrics'])
        common.require(common.read(root / 'daemon-transition.json') == {
            'state': state, 'before': list(identities['preparation']),
            'after': list(identities['measured']), 'status': 'PASS'}, 'daemon transition record differs')
        common.require(common.read(root / 'cache-identities-after-preparation.json') == reuse.cache_identity(root),
                       'cache namespace identity changed after preparation')
        common.require(result['paging_delta'] == reuse.paging_delta(state,
            replayed['preparation']['activation']['action_payload_snapshot'],
            replayed['measured']['activation']['action_payload_snapshot']), 'paging delta differs')
        if mode == 'minimal':
            common.require(identities['late-retrieval'] == identities['measured'], 'retrieval changed daemon')
        for phase in (('preparation-shutdown', 'final-shutdown') if state == 'restart_reuse' else ('final-shutdown',)):
            native = common.read(root / phase / 'native-result.json')
            boundary = common.read(root / phase / 'daemon-boundary.json')
            common.require(native['returncode'] == 0 and not native['timed_out']
                           and native['argv'] == commands['preparation']['shutdown_argv']
                           and boundary['old_identity_gone']
                           and (boundary['server'] is None or boundary['server'].get('status') == 'stale'),
                           'shutdown boundary differs')
        common.require(common.read(root / 'sources-before.json') == common.read(root / 'sources-after.json'),
                       'source inventory changed')
        behavior = common.read(root / 'normalizer-behavior/result.json')
        common.require(behavior == result['behavior'] and behavior['status'] == 'PASS', 'behavior binding differs')
        common.require(behavior['argv'] == [expected_artifact_path, '--json', '--outdir',
            str(root / 'normalizer-behavior/output'), str(root / 'normalizer-behavior/switch.yaml')]
            and (root / 'normalizer-behavior/switch.yaml').read_bytes() == h.m3_normalizer.INPUT,
            'behavior command or input differs')
        actual = h.m3_normalizer.validate_output(root / 'normalizer-behavior/output', behavior['returncode'])
        expected = common.read(seed / 'provenance/seed/normalizer-behavior/result.json')
        common.require(actual == behavior['output'] == expected['output']
                       and common.sha(root / 'normalizer-behavior/output/switch.json')
                       == behavior['output_sha256'] == expected['output_sha256'], 'behavior bytes differ')
    directories = ('preparation', 'measured', 'late-retrieval', 'preparation-shutdown',
                   'final-shutdown', 'normalizer-behavior')
    files = common.run_files(root, directories)
    for source in (manifest_path, frozen / 'bundle-sha256.json', frozen / 'candidate-binary.json',
                   frozen / 'preparation.json', seed / 'provenance/seed-proof.json'):
        files.append((source, Path('registration') / source.name))
    executable = h.m3_normalizer_warm.artifact_path(root, artifact)
    copied_artifact = None
    if executable.exists():
        common.require(executable.resolve().is_relative_to(root / 'base')
                       and stat.S_ISREG(executable.lstat().st_mode), 'unsafe materialized executable')
        copied_artifact = {'bytes': executable.stat().st_size, 'sha256': common.sha(executable)}
        if passed:
            common.require(copied_artifact == {'bytes': artifact['logical_bytes'], 'sha256': artifact['sha256']},
                           'behavior executable changed')
        files.append((executable, Path('executables/normalize_cmd')))
    common.require(not passed or copied_artifact is not None, 'passed case lost its executable')
    assessment = {'case': case, 'state': state, 'arm': arm, 'mode': mode, 'status': result['status'],
        'replayed_phases': replayed, 'daemon_identities': identities, 'physical_observations': observations,
        'artifact': copied_artifact, 'error': result.get('error'),
        'cleanup_or_provenance_error': result.get('cleanup_or_provenance_error'),
        'scope': 'Finite reuse, historical executable materialization boundaries and exact behavior/action observations; no semantic graph persistence, full-closure byte accounting or performance qualification'}
    common.preserve(evidence / (case + '-capture'), files, assessment,
        [Path(__file__).resolve(), Path(common.__file__).resolve()], frozen, bundle_sha, root)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path)
    parser.add_argument('--bundle-sha256', required=True)
    parser.add_argument('--case', required=True)
    args = parser.parse_args()
    capture(args.evidence, args.bundle_sha256, args.case)
