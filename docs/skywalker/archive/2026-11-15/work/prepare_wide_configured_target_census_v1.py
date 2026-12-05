"""Freeze one bounded wide configured-target census; never claim provider serialization."""
import argparse
import copy
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys
import types
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
PRIOR = WORK / 'results/skywalker-m3-wide-three/f862b1ba-v5'
CENSUS = WORK / 'results/skywalker-m3-wide-three/aef21097-survey-v1'
BUNDLE_SHA = 'eae2ae09ab074c150c426f3a7383286a6d833301fc7bd44ab5aa06be7e17e396'
EQUALITY_SHA = '7f47b6dbe6e0c8f609a92c2d38edf931059ddc2fb1ada6aad8832561fa6a8860'
CENSUS_BINDING_SHA = '1d7d1eb7b24f31a4b588057309558bd93941410c97ac25efc7d7e1de36bf6aff'
PROFILE_DIGEST = '2984500a9c698170d4c6260ef833852b2c931183316b6153d0a46b239c0c7f80'
TINY_DIGEST = '572fa526c5ae4defc122abcae6fe8d9def5ea5675aca243be591b16929c0df22'
ARM = 'candidate_action_paging_zero'
PRIOR_RUNNER = 'run_verified_wide_f862_v5.py'
RUNNER = 'run_verified_wide_configured_target_census_v1.py'
PAGING_FLAGS = ['--experimental_skywalker_page_runfiles_values',
                '--experimental_skywalker_runfiles_profile=wide-census-v1',
                '--experimental_skywalker_paging_budget_bytes=1073741824',
                '--experimental_skywalker_configured_target_census']
PROFILE_TEST_METHODS = set('tinyPreservesExistingAdmissionAndAccounting '
    'wideReservesOneWholeOperationWithoutChangingRecordOrRetryLimits '
    'fewPartitionsWithManyAliasesAreChargedOnBothPageAndSurvivingSlot '
    'finiteCountCapsDoNotSilentlyPromiseCartesianMaximumFitsRetainedLedger '
    'profileSelectionAndCanonicalBindingAreExact '
    'chargeArithmeticRejectsNegativeOversizedAndOverflowingDimensions'.split())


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


def child(root, name):
    relative = Path(name)
    require(not relative.is_absolute() and '..' not in relative.parts and name,
            'unsafe evidence member')
    path = root / relative
    require(path.resolve(strict=True).is_relative_to(root.resolve(strict=True)),
            'evidence member escapes its root')
    return path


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


def paging_protocol():
    return {'version': 1, 'flags': list(PAGING_FLAGS), 'profile': 'wide-census-v1',
            'profile_digest': PROFILE_DIGEST, 'root_bytes': 1 << 30,
            'retained_bytes': 192 << 20, 'workspace_bytes': 636 << 20,
            'record_bytes': 4 << 20, 'attempts': 4, 'reconstruction_passes': 65,
            'expected_published_pages': 23, 'cold_restoration_goal_pages': 23, 'cold_restoration_qualification_is_separate': True,
            'census_binding_sha256': CENSUS_BINDING_SHA,
            'survey_enabled': False, 'heap_qualification': False,
            'performance_claim': False, 'qualification': 'M3_HOLD'}


def add_paging_flags(commands):
    require(len(commands) == 1, 'paging expects one registered build command')
    argv = commands[0]['argv']
    require(argv.count('--noexecution_log_sort') == 1
            and argv[argv.index('--noexecution_log_sort') + 1] == '--',
            'final execution-sort flag changed')
    require(not any('skywalker_runfiles' in arg or 'skywalker_page_runfiles' in arg
                    or 'skywalker_paging_budget_bytes' in arg for arg in argv),
            'runfiles treatment or budget already present')
    offset = argv.index('--noexecution_log_sort')
    argv[offset:offset] = PAGING_FLAGS


def verify_command_changes(old_commands, commands, replacements):
    restored = relocate(copy.deepcopy(commands),
                        [(new, old) for old, new in reversed(replacements)])
    require(len(restored) == 1, 'paging expects one registered build command')
    argv = restored[0]['argv']
    require(argv.count('--noexecution_log_sort') == 1, 'execution-sort flag changed')
    offset = argv.index('--noexecution_log_sort')
    require(argv[offset - 4:offset] == PAGING_FLAGS
            and all(argv.count(flag) == 1 for flag in PAGING_FLAGS),
            'paging flags are missing, duplicated, reordered or misplaced')
    del argv[offset - 4:offset]
    require(restored == old_commands,
            'commands changed beyond binary/root substitution and four census/paging flags')


def adapt_runner(runner, old, binary, namespace):
    old_namespace = str(Path(old['run_root']).parent)
    for before, after in (
        ('REVISION = "' + old['candidate_commit'] + '"', 'REVISION = "' + binary['revision'] + '"'),
        ('CANDIDATE = "' + old['binary'] + '"', 'CANDIDATE = "' + binary['binary'] + '"'),
        ('CANDIDATE_SHA = "' + old['binary_sha256'] + '"', 'CANDIDATE_SHA = "' + binary['binary_sha256'] + '"'),
        ('NAMESPACE = Path("' + old_namespace + '")', 'NAMESPACE = Path("' + str(namespace) + '")'),
        ('ARMS = ("upstream", "candidate", "candidate_action_paging_zero")',
         'ARMS = ("candidate_action_paging_zero",)'),
        ('bundle["files"]["' + PRIOR_RUNNER + '"]', 'bundle["files"]["' + RUNNER + '"]'),
    ):
        runner = replace_once(runner, before, after)
    runner = replace_once(runner, '    return flags\n',
                          '    return flags + ' + repr(PAGING_FLAGS) + '\n')
    anchor = '    exact_option(argv, "host_linkopt", "-lstdc++")\n'
    runner = replace_once(runner, anchor,
        '    require(not any(arg.startswith("--noexperimental_skywalker") for arg in argv),\n'
        '            "negative SkyWalker treatment flags are not registered")\n'
        '    sort_offset = argv.index("--noexecution_log_sort")\n'
        '    require(argv[sort_offset - 4:sort_offset] == ' + repr(PAGING_FLAGS) + ',\n'
        '            "paging flags must immediately precede the final execution-sort flag")\n'
        + anchor)
    return runner


def verify_census():
    binding_path = CENSUS / 'survey-v3-run-binding.json'
    require(sha(binding_path) == CENSUS_BINDING_SHA, 'completed census binding changed')
    binding = read(binding_path)
    capture_root = CENSUS / (ARM + '-capture')
    assessment_path, capture_path = capture_root / 'assessment.json', capture_root / 'capture.json'
    require(sha(assessment_path) == binding['assessment_sha256']
            and sha(capture_path) == binding['capture_sha256'], 'completed census capture changed')
    assessment = read(assessment_path)
    require(assessment['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and assessment['exact_output_equality'], 'census capability did not pass')
    survey = assessment['runfiles_shape_survey']
    require(survey['status'] == 'COMPLETE_SCOPED_CENSUS'
            and survey['summary']['eligible'] == survey['summary']['complete'] == 23
            and survey['summary']['truncated'] == 0, 'census did not completely observe 23 pages')
    capture = read(capture_path)
    console = child(capture_root, 'run/console.log')
    require(sha(console) == capture['files']['run/console.log']['sha256']
            == binding['captured_files']['run/console.log'], 'census console changed')
    return [(binding_path, 'census-binding.json'), (assessment_path, 'census-assessment.json'),
            (capture_path, 'census-capture.json'), (console, 'census-console.log')]


def profile_test_evidence(binary, commit):
    """Require the actual committed native enum test, including its exact golden digest report."""
    root = Path(binary['commit_proof']).parent
    matches = []
    for label, validation in commit['validation'].items():
        summary_path = child(root, label + '/summary.json')
        require(sha(summary_path) == validation['summary_sha256'], 'native validation changed')
        summary = read(summary_path)
        for row in summary['targets']:
            if row['target'] != 'lib/skywalker/RunfilesAdmissionProfileTest':
                continue
            require(row['status'] == 'PASS' and row['testcases'] == 6
                    and row['failed_testcases'] == row['failure_elements'] == 0,
                    'native profile tests did not pass all six cases')
            run = summary_path.parent / row['target']
            paths = [(summary_path, 'profile-tests/summary.json')]
            for name in ('test.log', 'test.xml'):
                path = child(run, name)
                require(sha(path) == row['files'][name], 'native profile artifact changed')
                paths.append((path, 'profile-tests/' + name))
            validate_profile_xml(run / 'test.xml')
            log = (run / 'test.log').read_text()
            for name, digest in (('tiny-v1', TINY_DIGEST), ('wide-census-v1', PROFILE_DIGEST)):
                require(log.count('SKYWALKER_RUNFILES_ADMISSION_PROFILE ' + name + ' ' + digest) == 1,
                        'native profile digest report differs')
            matches.append(paths)
    require(len(matches) == 1, 'one committed native profile validation is required')
    return matches[0]


def validate_profile_xml(path):
    xml = ET.parse(path).getroot()
    cases = xml.findall('.//testcase')
    require(len(cases) == 6 and {case.get('name') for case in cases} == PROFILE_TEST_METHODS
            and all(case.get('classname') == 'com.google.devtools.build.lib.skywalker.RunfilesAdmissionProfileTest'
                    for case in cases)
            and not xml.findall('.//failure') and not xml.findall('.//error') and not xml.findall('.//skipped')
            and all(int(suite.get(field, '0')) == 0 for suite in xml.findall('.//testsuite')
                    for field in ('failures', 'errors', 'skipped')),
            'native profile XML did not execute all six exact passing cases')


def validate_sqlite_fixture(summary_path, log_path, xml_path, commit):
    """Bind the large physical-restoration prerequisite to the same committed source."""
    require(sum(v['summary_sha256'] == sha(summary_path)
                for v in commit['validation'].values()) == 1,
            'SQLite fixture summary is not bound to committed source')
    rows = [r for r in read(summary_path)['targets']
            if r['target'] == 'lib/skywalker/SkyWalkerRunfilesValuePagerTest']
    require(len(rows) == 1 and rows[0]['status'] == 'PASS'
            and rows[0]['failed_testcases'] == rows[0]['failure_elements'] == 0,
            'SQLite fixture target did not pass')
    require(sha(log_path) == rows[0]['files']['test.log']
            and sha(xml_path) == rows[0]['files']['test.xml'], 'SQLite fixture bytes changed')
    xml = ET.parse(xml_path).getroot()
    cases = [c for c in xml.findall('.//testcase')
             if c.get('name') == 'wideSqliteRestores1928NativeInputsAfterProducerAndOriginalClosureGc']
    require(len(cases) == 1 and cases[0].get('classname') ==
            'com.google.devtools.build.lib.skywalker.SkyWalkerRunfilesValuePagerTest'
            and not list(cases[0]), 'large SQLite fixture was not executed successfully')
    marker = 'SKYWALKER_WIDE_SQLITE_ADMISSION '
    lines = [line for line in Path(log_path).read_text().splitlines() if marker in line]
    require(len(lines) == 1 and re.fullmatch(r'\.*', lines[0].split(marker, 1)[0]) is not None,
            'large SQLite fixture measurement missing or duplicated')
    raw = lines[0].split(marker, 1)[1]
    measured, root = raw.rsplit(' root=', 1)
    match = re.fullmatch(r'Snapshot\[limitBytes=([0-9]+), usedBytes=([0-9]+), peakBytes=([0-9]+)\]', root)
    require(match is not None, 'SQLite fixture root accounting malformed')
    limit, used, peak = map(int, match.groups())
    require(limit == 1 << 30 and used == 192 << 20 and used <= peak <= limit,
            'SQLite fixture root accounting exceeded')
    from parse_runfiles_admission_v1 import parse, PREFIX
    report = parse(PREFIX + measured + ' retainedBytes=201326592 workspaceBytes=666894336'
                   ' minimumRootBytes=1073741824', expected_publications=1, expected_first_restores=1)
    operation = report['record']['measurement']['lastSuccessfulRestore']
    require(operation['traversal']['nodes'] == 3922
            and operation['traversal']['examinedEdges'] == 5909
            and operation['traversal']['maximumDepth'] == 62,
            'large SQLite fixture shape differs')
    return {'measurement': report, 'root_limit_bytes': limit,
            'root_used_bytes': used, 'root_peak_bytes': peak}


def sqlite_fixture_evidence(binary, commit):
    root = Path(binary['commit_proof']).parent
    matches = []
    for label in commit['validation']:
        summary = child(root, label + '/summary.json')
        if not any(row['target'] == 'lib/skywalker/SkyWalkerRunfilesValuePagerTest'
                   for row in read(summary)['targets']):
            continue
        run = summary.parent / 'lib/skywalker/SkyWalkerRunfilesValuePagerTest'
        validate_sqlite_fixture(summary, run / 'test.log', run / 'test.xml', commit)
        matches.append([(summary, 'sqlite-fixture/summary.json'),
                        (run / 'test.log', 'sqlite-fixture/test.log'),
                        (run / 'test.xml', 'sqlite-fixture/test.xml')])
    require(len(matches) == 1, 'one committed large SQLite fixture required')
    return matches[0]


CENSUS_TESTS = {
    'lib/skyframe/SkyWalkerConfiguredTargetCensusTest': (
        'freshRuleAndEveryCompletionAreSeparateAndOnlyScalarTextSurvives',
        'completionNeverOpensNativeOrForeignLazyValues',
        'admissionFailureCountsObservationsWithoutOpeningValues',
        'fieldAndDistinctSignatureLimitsRemainExplicit',
        'providerLimitReportsExactOmissionsWithoutRenderingPayloads',
        'closeReportsOutsideMonitorAndRefundsEvenWhenReporterFails'),
    'lib/buildtool/SkyWalkerConfiguredTargetCensusIntegrationTest': (
        'freshNativeAndStarlarkProvidersCountWithoutNativePublisher',
        'defaultDoesNotCollectOrEmitRecords', 'insufficientBudgetFailsBeforeLoading',
        'censusRequiresSkyWalkerBeforeLoading'),
}


def configured_target_test_evidence(binary, commit):
    root = Path(binary['commit_proof']).parent
    result = []
    found = set()
    for label, validation in commit['validation'].items():
        summary_path = child(root, label + '/summary.json')
        require(sha(summary_path) == validation['summary_sha256'], 'Native census summary changed')
        for row in read(summary_path)['targets']:
            target = row['target']
            if target not in CENSUS_TESTS:
                continue
            require(target not in found and row['status'] == 'PASS'
                    and row['testcases'] == len(CENSUS_TESTS[target])
                    and row['failed_testcases'] == row['failure_elements'] == 0, 'Native census tests differ')
            found.add(target)
            folder = summary_path.parent / target
            cases = ET.parse(folder / 'test.xml').getroot().findall('.//testcase')
            require(len(cases) == len(CENSUS_TESTS[target])
                    and {case.get('name') for case in cases} == set(CENSUS_TESTS[target])
                    and all(len(case) == 0 for case in cases), 'Native census assertions did not execute')
            destination = 'configured-target-tests/' + target.rsplit('/', 1)[1] + '/'
            result.append((summary_path, destination + 'summary.json'))
            for name in ('test.log', 'test.xml'):
                require(sha(folder / name) == row['files'][name], 'Native census artifact changed')
                result.append((folder / name, destination + name))
    require(found == set(CENSUS_TESTS), 'Missing native census prerequisites')
    return result


def wrapper_files():
    return ('prepare_wide_configured_target_census_v1.py',
            'capture_wide_configured_target_census_v1.py',
            'parse_runfiles_admission_v1.py', 'parse_action_payload_diagnostics_v2.py',
            'parse_configured_target_census_v1.py',
            'test_parse_configured_target_census_v1.py',
            'test_prepare_wide_configured_target_census_v1.py')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--binary-record', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    parser.add_argument('--namespace', type=Path, required=True)
    args = parser.parse_args()
    require(sys.platform == 'linux', 'Linux paths required')
    for path in (args.binary_record, args.evidence, args.namespace):
        require(path.is_absolute() and path.resolve() == path, 'noncanonical path')
    require(args.evidence.is_relative_to(WORK / 'results/skywalker-m3-wide-three')
            and not args.evidence.exists(), 'fresh owned evidence destination required')
    require(args.namespace.parent == Path('/home/jgett/skywalker-m3-wide-20261114')
            and args.namespace.parent.resolve(strict=True) == args.namespace.parent
            and not args.namespace.exists(), 'fresh owned run namespace required')
    prior = PRIOR / 'frozen'
    require(sha(prior / 'bundle-sha256.json') == BUNDLE_SHA, 'prior bundle changed')
    index = read(prior / 'bundle-sha256.json')
    for name, digest in index['files'].items():
        require(sha(child(prior, name)) == digest, 'prior member changed: ' + name)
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
        path = child(upstream, row['file'])
        require(sha(path) == row['sha256'] and path.stat().st_size == row['bytes'],
                'retained upstream executable changed')
    census_files = verify_census()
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
    native_files = (profile_test_evidence(binary, commit) + sqlite_fixture_evidence(binary, commit)
                    + configured_target_test_evidence(binary, commit))
    old = read(prior / (ARM + '-prepared.json'))
    contract_name = 'skywalker/docs/skywalker/benchmark-contract.json'
    require(contract_name in index['files'] and sha(prior / contract_name) == old['contract_sha256'],
            'runtime benchmark contract differs')
    replacements = [(old['binary'], binary['binary']),
                    (str(Path(old['run_root']).parent), str(args.namespace))]
    manifest = relocate(copy.deepcopy(old), replacements)
    manifest.update(binary_sha256=binary['binary_sha256'], candidate_commit=binary['revision'],
                    candidate_provenance_sha256=sha(args.binary_record),
                    prior_prepared_manifest_sha256=sha(prior / (ARM + '-prepared.json')),
                    prior_bundle_sha256=BUNDLE_SHA)
    add_paging_flags(manifest['commands'])
    verify_command_changes(old['commands'], manifest['commands'], replacements)
    protocol = copy.deepcopy(old['capability_protocol'])
    for name in ('changes_from_v4', 'prior_outcome', 'prior_registration_sha256'):
        protocol.pop(name, None)
    protocol.update(protocol_version='wide-configured-target-census-v1', arm_order=[ARM],
        candidate_revision=binary['revision'], prior_bundle_sha256=BUNDLE_SHA,
        prior_equality_sha256=EQUALITY_SHA, runfiles_paging=paging_protocol(),
        scope='Single fresh bounded configured-target scalar census; sealed v5 upstream output equality',
        changes_from_v5=['Recorded committed validation binary and fresh owned namespace',
                         'Exactly four explicit runfiles profile/activation/root/census flags',
                         'Complete fresh-factory scalar census; report cold-restoration counts separately'],
        performance_claim=False, heap_qualification=False)
    protocol['not_proven'] = [v for v in protocol['not_proven'] if v != 'cross-arm byte equality']
    protocol['not_proven'] += ['Whole native or process heap bound', 'M1/M2/M3 completion',
                              'Paired performance improvement', 'Unobserved provider or shape closure']
    protocol['gates'] += ['Three exact retained upstream executable hashes',
                          'Exactly 23 committed rich pages; no cold-restoration qualification in this census',
                          'Complete bounded fresh-factory provider/rule signatures with no omission',
                          'Zero unsupported, failure, synchronous-cold, pending serialization and cleanup debt',
                          'Exact native-tested profile digest and declared budget/shape accounting']
    manifest['capability_protocol'] = protocol
    runner = adapt_runner((prior / PRIOR_RUNNER).read_text(), old, binary, args.namespace)
    admission = types.ModuleType('wide_runfiles_admission')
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
    evidence_files = [(prior / 'bundle-sha256.json', 'v5-bundle-sha256.json'),
        (prior / (ARM + '-prepared.json'), 'v5-prepared.json'),
        (prior / PRIOR_RUNNER, 'v5-runner.py'),
        (PRIOR / 'three-arm-output-equality.json', 'v5-output-equality.json'),
        (upstream / 'capture.json', 'v5-upstream-capture.json'),
        (upstream / 'assessment.json', 'v5-upstream-assessment.json'),
        (args.binary_record, 'candidate-binary.json'),
        (Path(binary['build_log']), 'candidate-build.log'),
        (Path(binary['commit_proof']), 'candidate-commit.json'),
        (Path(binary['source_verification']), 'candidate-source-verification.json'),
        *census_files, *native_files]
    for source, name in evidence_files:
        target = provenance / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        require(sha(source) == sha(target), 'copied provenance changed')
    for name in wrapper_files():
        shutil.copyfile(WORK / name, frozen / name)
    (frozen / RUNNER).write_text(runner)
    dump(frozen / 'protocol-registration.json', protocol)
    manifest['protocol_sha256'] = sha(frozen / 'protocol-registration.json')
    dump(frozen / (ARM + '-prepared.json'), manifest)
    registration = {'status': 'PREPARED_NOT_EXECUTED', 'namespace': str(args.namespace),
        'arm': ARM, 'source_revision': binary['revision'], 'source_snapshot': binary['snapshot'],
        'binary_record_sha256': sha(args.binary_record), 'prior_bundle_sha256': BUNDLE_SHA,
        'prior_equality_sha256': EQUALITY_SHA, 'census_binding_sha256': CENSUS_BINDING_SHA,
        'runfiles_paging': paging_protocol(), 'upstream_capture': str(upstream),
        'performance_claim': False, 'qualification': 'M3_HOLD'}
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
