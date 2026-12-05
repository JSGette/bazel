"""Freeze one new-binary wide diagnostic arm using the unchanged sealed v5 oracle."""
import argparse
import copy
import hashlib
import json
from pathlib import Path
import shutil
import sys
import types

sys.dont_write_bytecode = True
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
PRIOR = WORK / 'results/skywalker-m3-wide-three/f862b1ba-v5'
BUNDLE_SHA = 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396'
EQUALITY_SHA = '7f47b6dbe6e0c8f609a92c2d38edf931059ddc2fb1ada6aad8832561fa6a8860'
ARM = 'candidate_action_paging_zero'
RUNNER = 'run_verified_wide_f862_v5.py'
SURVEY_FLAGS = ['--experimental_skywalker_runfiles_shape_survey',
                '--experimental_skywalker_paging_budget_bytes=67108864']


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def dump(path, value):
    with Path(path).open('x') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')


def relocate(value, replacements):
    if isinstance(value, str):
        for old, new in replacements:
            value = value.replace(old, new)
        return value
    if isinstance(value, list):
        return [relocate(item, replacements) for item in value]
    if isinstance(value, dict):
        return {key: relocate(item, replacements) for key, item in value.items()}
    return value


def replace_once(value, old, new):
    require(value.count(old) == 1, 'runner anchor changed: ' + old)
    return value.replace(old, new, 1)


def survey_protocol():
    from parse_runfiles_shape_survey_v3 import QUOTAS
    return {'version': 3, 'flags': list(SURVEY_FLAGS), 'quotas': dict(QUOTAS),
        'record_limit': 64, 'concurrent_limit': 4, 'record_character_limit': 16384,
        'required_skips': 0, 'required_truncations': 0, 'finite_runfiles_paging': False,
        'scope': 'Bounded typed runfiles shape census including exact native resolved-wrapper delegate edges',
        'whole_object_closure': False, 'paging_coverage': False,
        'heap_qualification': False, 'performance_claim': False}


def add_survey_flags(commands):
    require(len(commands) == 1, 'survey expects one registered build command')
    argv = commands[0]['argv']
    require(argv.count('--noexecution_log_sort') == 1
            and argv[argv.index('--noexecution_log_sort') + 1] == '--',
            'survey requires the unchanged final execution-sort flag')
    require(not any('skywalker_runfiles_shape_survey' in arg
                    or 'skywalker_paging_budget_bytes' in arg for arg in argv),
            'survey or budget flag is already present')
    offset = argv.index('--noexecution_log_sort')
    argv[offset:offset] = SURVEY_FLAGS


def verify_command_changes(old_commands, commands, replacements, survey):
    restored = relocate(copy.deepcopy(commands),
                        [(new, old) for old, new in reversed(replacements)])
    if survey:
        require(len(restored) == 1, 'survey expects one registered build command')
        argv = restored[0]['argv']
        require(argv.count('--noexecution_log_sort') == 1, 'execution-sort flag changed')
        offset = argv.index('--noexecution_log_sort')
        require(argv[offset - 2:offset] == SURVEY_FLAGS
                and all(argv.count(flag) == 1 for flag in SURVEY_FLAGS),
                'survey flags are missing, duplicate, reordered, or misplaced')
        del argv[offset - 2:offset]
    require(restored == old_commands,
            'command changed beyond executable/root substitution and registered survey flags')


def adapt_runner(runner, old, binary, namespace, survey=False):
    old_namespace = str(Path(old['run_root']).parent)
    for before, after in (
        ('REVISION = "' + old['candidate_commit'] + '"', 'REVISION = "' + binary['revision'] + '"'),
        ('CANDIDATE = "' + old['binary'] + '"', 'CANDIDATE = "' + binary['binary'] + '"'),
        ('CANDIDATE_SHA = "' + old['binary_sha256'] + '"', 'CANDIDATE_SHA = "' + binary['binary_sha256'] + '"'),
        ('NAMESPACE = Path("' + old_namespace + '")', 'NAMESPACE = Path("' + str(namespace) + '")'),
        ('ARMS = ("upstream", "candidate", "candidate_action_paging_zero")',
         'ARMS = ("candidate_action_paging_zero",)'),
    ):
        runner = replace_once(runner, before, after)
    if survey:
        runner = replace_once(runner, '    return flags\n',
                              '    return flags + ' + repr(SURVEY_FLAGS) + '\n')
        anchor = '    exact_option(argv, "host_linkopt", "-lstdc++")\n'
        runner = replace_once(runner, anchor,
            '    require(not any(arg.startswith("--noexperimental_skywalker") for arg in argv),\n'
            '            "negative SkyWalker treatment flags are not registered")\n'
            '    sort_offset = argv.index("--noexecution_log_sort")\n'
            '    require(argv[sort_offset - 2:sort_offset] == ' + repr(SURVEY_FLAGS) + ',\n'
            '            "survey flags must immediately precede the final execution-sort flag")\n'
            + anchor)
    return runner


def wrapper_files(survey):
    files = ['prepare_wide_diagnostics_v1.py', 'capture_wide_diagnostics_v1.py',
             'parse_action_payload_diagnostics_v2.py']
    if survey:
        files += ['parse_runfiles_shape_survey_v3.py', 'test_wide_diagnostics_survey_v1.py']
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--binary-record', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--namespace', type=Path, required=True)
    parser.add_argument('--runfiles-shape-survey', action='store_true',
                        help='Require a complete bounded v3 census; no paging or heap qualification')
    args = parser.parse_args()
    require(sys.platform == 'linux', 'Linux paths required')
    for path in (args.binary_record, args.evidence, args.namespace):
        require(path.is_absolute() and path.resolve() == path, 'noncanonical path')
    require(args.evidence.is_relative_to(WORK / 'results/skywalker-m3-wide-three')
            and not args.evidence.exists(), 'evidence must be a fresh owned destination')
    require(args.namespace.parent == Path('/home/jgett/skywalker-m3-wide-20261114')
            and args.namespace.parent.resolve(strict=True) == args.namespace.parent
            and not args.namespace.exists(), 'run namespace must be fresh and owned')
    prior = PRIOR / 'frozen'
    require(sha(prior / 'bundle-sha256.json') == BUNDLE_SHA, 'prior bundle changed')
    index = read(prior / 'bundle-sha256.json')
    for name, digest in index['files'].items():
        relative = Path(name)
        require(not relative.is_absolute() and '..' not in relative.parts
                and (prior / name).resolve(strict=True).is_relative_to(prior)
                and sha(prior / name) == digest, 'prior member changed: ' + name)
    require(sha(PRIOR / 'three-arm-output-equality.json') == EQUALITY_SHA,
            'sealed output equality changed')
    equality = read(PRIOR / 'three-arm-output-equality.json')
    require(equality['status'] == 'THREE_ARM_EXACT_OUTPUTS_PASS' and equality['all_equal'],
            'prior equality did not pass')
    upstream = PRIOR / 'upstream-capture'
    require(sha(upstream / 'capture.json') == equality['arms']['upstream']['capture_sha256']
            and sha(upstream / 'assessment.json') == equality['arms']['upstream']['assessment_sha256'],
            'upstream capture binding changed')
    for row in read(upstream / 'assessment.json')['executables'].values():
        path = upstream / row['file']
        require(path.resolve(strict=True).is_relative_to(upstream)
                and sha(path) == row['sha256'] and path.stat().st_size == row['bytes'],
                'retained upstream executable changed')
    binary = read(args.binary_record)
    for field in ('build_log', 'commit_proof', 'source_verification'):
        require(sha(binary[field]) == binary[field + '_sha256'], 'binary proof changed: ' + field)
    commit, verification = read(binary['commit_proof']), read(binary['source_verification'])
    require(commit['revision'] == binary['revision'] == verification['revision']
            and commit['tree'] == binary['tree'] and commit['snapshot'] == binary['snapshot']
            and commit['snapshot_manifest_sha256'] == binary['snapshot_manifest_sha256']
            and verification['substantive_source_mismatches'] == [], 'binary source binding differs')
    require(sha(binary['binary']) == binary['binary_sha256']
            and Path(binary['binary']).stat().st_size == binary['binary_bytes'], 'binary changed')
    old = read(prior / (ARM + '-prepared.json'))
    contract_name = 'skywalker/docs/skywalker/benchmark-contract.json'
    require(contract_name in index['files']
            and sha(prior / contract_name) == old['contract_sha256'],
            'runtime benchmark contract is missing or differs')
    old_namespace = str(Path(old['run_root']).parent)
    replacements = [(old['binary'], binary['binary']), (old_namespace, str(args.namespace))]
    manifest = relocate(copy.deepcopy(old), replacements)
    manifest['binary_sha256'] = binary['binary_sha256']
    manifest['candidate_commit'] = binary['revision']
    manifest['candidate_provenance_sha256'] = sha(args.binary_record)
    manifest['prior_prepared_manifest_sha256'] = sha(prior / (ARM + '-prepared.json'))
    manifest['prior_bundle_sha256'] = BUNDLE_SHA
    if args.runfiles_shape_survey:
        add_survey_flags(manifest['commands'])
    verify_command_changes(old['commands'], manifest['commands'], replacements,
                           args.runfiles_shape_survey)
    protocol = copy.deepcopy(old['capability_protocol'])
    for name in ('changes_from_v4', 'prior_outcome', 'prior_registration_sha256'):
        protocol.pop(name, None)
    protocol.update(protocol_version='wide-diagnostics-v1', arm_order=[ARM],
        candidate_revision=binary['revision'], prior_bundle_sha256=BUNDLE_SHA,
        scope='Single fresh capability/diagnostic arm compared to sealed v5 upstream output bytes; no paired performance claim',
        changes_from_v5=['Recorded validation binary and source revision',
                         'Fresh isolated output/cache/temp namespace',
                         'Bounded inner action-payload diagnostics parser v2; unchanged workload flags and producer/behavior oracle'],
        prior_equality_sha256=EQUALITY_SHA,
        diagnostic_limitations=['Record cap 64 and within-record quotas remain explicit',
                               'Diagnostics do not prove codec applicability or identity coverage',
                               'Synchronous cold-read counters are observations, not physical I/O counts'])
    protocol['not_proven'] = [v for v in protocol['not_proven'] if v != 'cross-arm byte equality']
    protocol['gates'] += ['New executable bytes equal the retained v5 upstream artifacts',
                          'Diagnostic summary/count/sequence/field/size bounds pass parser v2']
    if args.runfiles_shape_survey:
        protocol['protocol_version'] = 'wide-diagnostics-survey-v3'
        protocol['runfiles_shape_survey'] = survey_protocol()
        protocol['changes_from_v5'][-1] = (
            'Bounded inner action-payload diagnostics parser v2; unchanged producer/behavior oracle')
        protocol['changes_from_v5'] += [
            'Opt-in bounded v3 shape census and 64 MiB shared paging workspace budget']
        protocol['gates'] += [
            'V3 complete scoped census with positive eligible count, zero skips and zero truncations',
            'V3 eligible count equals all v2 RunfilesArtifactValue records; v2 omitted count is zero']
        protocol['diagnostic_limitations'] += [
            'Survey quotas do not increase codec admission; finite runfiles paging remains off',
            'Exact native resolved-wrapper delegate edges are included; other metadata interiors, full object closure, paging coverage and heap qualification are excluded']
    manifest['capability_protocol'] = protocol
    runner = adapt_runner((prior / RUNNER).read_text(), old, binary, args.namespace,
                          args.runfiles_shape_survey)
    admission = types.ModuleType('wide_diagnostic_admission')
    admission.__file__ = str(args.evidence / 'frozen' / RUNNER)
    exec(compile(runner, admission.__file__, 'exec'), admission.__dict__)
    command, _ = admission.validate_manifest(manifest, ARM)
    sys.path.insert(0, str(prior / 'skywalker/scripts/skywalker'))
    import workload_commands
    workload_commands.verify_snapshot({'snapshot': command['cwd'], 'readonly': True,
        'inventory': command['inventory'], 'inventory_sha256': command['inventory_sha256']})
    for name, row in manifest['behavior_source_justification'].items():
        require(sha(Path(command['cwd']) / name) == row['sha256'], 'behavior source changed')
    frozen = args.evidence / 'frozen'
    frozen.mkdir(parents=True)
    for name, digest in index['files'].items():
        if name.startswith('skywalker/'):
            target = frozen / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(prior / name, target)
            require(sha(target) == digest, 'runtime copy differs')
    provenance = frozen / 'provenance'
    provenance.mkdir()
    for source, name in ((prior / 'bundle-sha256.json', 'v5-bundle-sha256.json'),
                         (prior / (ARM + '-prepared.json'), 'v5-prepared.json'),
                         (prior / RUNNER, 'v5-runner.py'),
                         (PRIOR / 'three-arm-output-equality.json', 'v5-output-equality.json'),
                         (upstream / 'capture.json', 'v5-upstream-capture.json'),
                         (upstream / 'assessment.json', 'v5-upstream-assessment.json'),
                         (args.binary_record, 'candidate-binary.json')):
        shutil.copyfile(source, provenance / name)
    for name in wrapper_files(args.runfiles_shape_survey):
        shutil.copyfile(WORK / name, frozen / name)
    (frozen / RUNNER).write_text(runner)
    dump(frozen / 'protocol-registration.json', protocol)
    manifest['protocol_sha256'] = sha(frozen / 'protocol-registration.json')
    dump(frozen / (ARM + '-prepared.json'), manifest)
    registration = {'status': 'PREPARED_NOT_EXECUTED',
        'namespace': str(args.namespace), 'arm': ARM, 'source_revision': binary['revision'],
        'source_snapshot': binary['snapshot'], 'binary_record_sha256': sha(args.binary_record),
        'prior_bundle_sha256': BUNDLE_SHA, 'prior_equality_sha256': EQUALITY_SHA,
        'upstream_capture': str(upstream), 'performance_claim': False, 'qualification': 'M3_HOLD'}
    if args.runfiles_shape_survey:
        registration['runfiles_shape_survey'] = True
    dump(frozen / 'registration.json', registration)
    hashes = {path.relative_to(frozen).as_posix(): sha(path)
              for path in sorted(frozen.rglob('*')) if path.is_file()}
    dump(frozen / 'bundle-sha256.json', {'files': hashes})
    require(all(sha(frozen / name) == digest for name, digest in hashes.items()), 'new bundle changed')
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'bundle': str(frozen),
                      'bundle_sha256': sha(frozen / 'bundle-sha256.json'),
                      'namespace': str(args.namespace), 'files': len(hashes)}))


if __name__ == '__main__':
    main()
