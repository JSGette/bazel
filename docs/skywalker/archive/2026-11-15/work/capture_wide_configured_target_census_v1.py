"""Preserve a frozen wide configured-target census without provider-serialization qualification."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys
import types

sys.dont_write_bytecode = True
import prepare_wide_configured_target_census_v1 as prep
from parse_action_payload_diagnostics_v2 import parse_diagnostics

PASS = 'EXACT_OUTPUTS_AND_COMPLETE_CONFIGURED_TARGET_CENSUS_PASS'
FAILED = 'WIDE_CONFIGURED_TARGET_CENSUS_CAPABILITY_FAILED'
HELPERS = {'runner_sha256': 'workload_smoke.py', 'normalizer_oracle_sha256': 'm3_normalizer.py',
           'wide_three_oracle_sha256': 'm3_wide_three.py', 'benchmark_sha256': 'benchmark.py',
           'snapshot_verifier_sha256': 'workload_commands.py', 'cache_verifier_sha256': 'workload_cache.py'}
SNAPSHOT_FIELDS = set('serializations deserializations publications evictions residentHandles '
    'registeredHandles unsupportedValues failures encodedResidentBytes peakBufferBytes '
    'synchronousColdReads encodedResidentTargetBytes encodedResidentPressureDebtBytes '
    'peakEncodedResidentBytes leasedEncodedResidentBytes handoffProtectedEncodedResidentBytes '
    'unpublishedEncodedResidentBytes pendingSerializationHandles unmeasuredResidentHandles '
    'pressureSweeps pressureCandidatesExamined pressureEvictions pressureSchedulingFailures '
    'queuedEvictionCandidates pendingCleanupKeys cleanupTasks cleanupRemovals cleanupDroppedKeys '
    'cleanupFailures cleanupSchedulingFailures'.split())
ZERO_FIELDS = set('unsupportedValues failures synchronousColdReads encodedResidentTargetBytes '
    'encodedResidentBytes encodedResidentPressureDebtBytes pendingSerializationHandles '
    'unmeasuredResidentHandles pendingCleanupKeys cleanupDroppedKeys cleanupFailures '
    'cleanupSchedulingFailures pressureSchedulingFailures'.split())
require, sha, read, dump, child = prep.require, prep.sha, prep.read, prep.dump, prep.child


def validate_mode(registration, protocol, manifest, old):
    require(protocol['protocol_version'] == 'wide-configured-target-census-v1'
            and registration['runfiles_paging'] == protocol['runfiles_paging'] == prep.paging_protocol()
            and manifest['capability_protocol'] == protocol, 'registered paging protocol differs')
    replacements = [(old['binary'], manifest['binary']),
                    (str(Path(old['run_root']).parent), registration['namespace'])]
    prep.verify_command_changes(old['commands'], manifest['commands'], replacements)


def telemetry(console, snapshot):
    require(set(snapshot) == SNAPSHOT_FIELDS, 'unknown or missing ordinary pager counters')
    require(all(type(value) is int and 0 <= value <= 2**63 - 1 for value in snapshot.values()),
            'invalid or overflowing ordinary pager counter')
    require(all(snapshot[name] == 0 for name in ZERO_FIELDS),
            'ordinary pager unsupported/failure/cold/pending/cleanup gate failed')
    require(snapshot['deserializations'] > 0 and snapshot['evictions'] > 0
            and snapshot['publications'] > 0 and 0 < snapshot['peakBufferBytes'] <= 1 << 30,
            'paging activity or root peak is invalid')
    require('SkyWalker runfiles-shape survey' not in console
            and 'SKYWALKER_RUNFILES_SHAPE ' not in console,
            'unregistered shape survey telemetry appeared')
    diagnostics = parse_diagnostics(console)
    require(diagnostics['summary']['records'] == diagnostics['summary']['omitted'] == 0,
            'unsupported registrations were diagnosed')
    from parse_runfiles_admission_v1 import parse_record, PREFIX as ADMISSION_PREFIX
    from parse_configured_target_census_v1 import parse as parse_census
    reports = [line for line in console.splitlines()
               if line.removeprefix('INFO: ').startswith(ADMISSION_PREFIX)]
    require(len(reports) == 1, 'Exactly one admission observation is required')
    admitted = parse_record(reports[0])
    measurement = admitted['measurement']
    require(measurement['committedPublications'] == 23, 'Rich page publication census differs')
    census = parse_census(console.splitlines())
    exported = {tuple(row['fields'][4:8]) for row in census['signatures']
                if row['fields'][0] == 'provider' and row['fields'][3] == 'starlark'}
    require(all(any('rules_go' in key[0] and key[1:] == ('go/private', 'providers.bzl', name)
                    for key in exported) for name in ('GoInfo', 'GoArchive')),
            'Required real rules_go provider families were not observed')
    return {'configured_target_census': census, 'diagnostics': diagnostics,
            'ordinary_pager': snapshot, 'runfiles_admission_observation': admitted,
            'distinct_restored_rich_pages': measurement['firstRestoredPages'],
            'rich_restoration_coverage_complete': measurement['firstRestoredPages'] == 23,
            'rich_restoration_qualification_scope': 'Observation only in this census; the separate '
                 '23-page restoration gate is unchanged',
            'serialized_provider_coverage_claim': False}


def validate_provenance(frozen, registration, manifest):
    root = frozen / 'provenance'
    binary = read(root / 'candidate-binary.json')
    require(sha(root / 'candidate-binary.json') == registration['binary_record_sha256']
            == manifest['candidate_provenance_sha256'], 'binary record binding changed')
    for field, name in (('build_log', 'candidate-build.log'), ('commit_proof', 'candidate-commit.json'),
                        ('source_verification', 'candidate-source-verification.json')):
        require(sha(root / name) == binary[field + '_sha256'], 'copied binary proof changed')
    commit, source = read(root / 'candidate-commit.json'), read(root / 'candidate-source-verification.json')
    require(binary['revision'] == manifest['candidate_commit'] == registration['source_revision']
            == commit['revision'] == source['revision']
            and binary['snapshot'] == registration['source_snapshot'] == commit['snapshot']
            and binary['tree'] == commit['tree']
            and binary['snapshot_manifest_sha256'] == commit['snapshot_manifest_sha256']
            and source['substantive_source_mismatches'] == [], 'source provenance differs')
    require(binary['binary'] == manifest['binary'] and binary['binary_sha256'] == manifest['binary_sha256'],
            'binary path or digest differs')
    summary_path = root / 'profile-tests/summary.json'
    summary = read(summary_path)
    require(sum(v['summary_sha256'] == sha(summary_path) for v in commit['validation'].values()) == 1,
            'native profile summary is not bound to committed source')
    rows = [r for r in summary['targets'] if r['target'] == 'lib/skywalker/RunfilesAdmissionProfileTest']
    require(len(rows) == 1 and rows[0]['status'] == 'PASS' and rows[0]['testcases'] == 6
            and rows[0]['failed_testcases'] == rows[0]['failure_elements'] == 0,
            'native profile validation is incomplete')
    for name in ('test.xml', 'test.log'):
        require(sha(root / 'profile-tests' / name) == rows[0]['files'][name], 'native profile bytes changed')
    prep.validate_profile_xml(root / 'profile-tests/test.xml')
    log = (root / 'profile-tests/test.log').read_text()
    require(log.count('SKYWALKER_RUNFILES_ADMISSION_PROFILE wide-census-v1 ' + prep.PROFILE_DIGEST) == 1,
            'native profile golden digest differs')
    prep.validate_sqlite_fixture(root / 'sqlite-fixture/summary.json',
                                root / 'sqlite-fixture/test.log',
                                root / 'sqlite-fixture/test.xml', commit)
    require(sha(root / 'census-binding.json') == prep.CENSUS_BINDING_SHA
            == registration['census_binding_sha256'], 'census provenance changed')
    binding, census = read(root / 'census-binding.json'), read(root / 'census-assessment.json')
    require(sha(root / 'census-assessment.json') == binding['assessment_sha256']
            and sha(root / 'census-capture.json') == binding['capture_sha256']
            and sha(root / 'census-console.log') == binding['captured_files']['run/console.log']
            and census['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'
            and census['runfiles_shape_survey']['summary']['complete'] == 23,
            'complete scoped census provenance differs')
    for target, methods in prep.CENSUS_TESTS.items():
        folder = root / 'configured-target-tests' / target.rsplit('/', 1)[1]
        summary_path = folder / 'summary.json'
        require(sum(v['summary_sha256'] == sha(summary_path) for v in commit['validation'].values()) == 1,
                'Native census summary is not bound to committed source')
        rows = [row for row in read(summary_path)['targets'] if row['target'] == target]
        require(len(rows) == 1 and rows[0]['status'] == 'PASS'
                and rows[0]['testcases'] == len(methods)
                and rows[0]['failed_testcases'] == rows[0]['failure_elements'] == 0,
                'Native census prerequisites differ')
        for name in ('test.xml', 'test.log'):
            require(sha(folder / name) == rows[0]['files'][name], 'Native census prerequisite changed')
        cases = prep.ET.parse(folder / 'test.xml').getroot().findall('.//testcase')
        require(len(cases) == len(methods) and {case.get('name') for case in cases} == set(methods)
                and all(len(case) == 0 and case.get('classname') ==
                    'com.google.devtools.build.' + target.replace('/', '.') for case in cases),
                'Native census assertion identity differs')
    return binary


def validate_raw_binding(frozen, captured, manifest, registration, registered, result, members):
    """Bind actual argv, frozen runtime, source snapshots and shutdown before accepting telemetry."""
    command = manifest['commands'][0]
    run = read(captured / 'run/manifest.json')
    shutdown = read(captured / 'run/shutdown/result.json')
    admission = read(captured / (prep.ARM + '-resource-admission.json'))
    require(run['prepared'] == manifest and run['registered'] == command,
            'raw manifest belongs to another registration')
    require(result['argv'] == command['argv'] and shutdown['argv'] == command['shutdown_argv'],
            'actual build/shutdown command differs')
    require(run['binary_sha256'] == manifest['binary_sha256']
            and run['build_timeout_seconds'] == manifest['build_timeout_seconds'], 'run binary/timeout differs')
    require(all(run['environment'].get(k) == v for k, v in command['environment'].items()),
            'run environment differs')
    for field, filename in HELPERS.items():
        require(run[field] == members['skywalker/scripts/skywalker/' + filename], 'runtime helper differs')
    require(registered['arm'] == prep.ARM and registered['status'] == 'REGISTERED_CAPABILITY_PASS'
            and registered['runner_returncode'] == 0 and registered['frozen_bundle_unchanged'] is True
            and registered['workload_result_sha256'] == sha(captured / 'run/result.json')
            and registered['workload_status'] == result['status']
            and registered['activation']['status'] == 'PASS', 'registered run did not pass')
    runner = types.ModuleType('captured_wide_activation_replay')
    runner.__file__ = str(frozen / prep.RUNNER)
    exec(compile((frozen / prep.RUNNER).read_text(), runner.__file__, 'exec'), runner.__dict__)
    require(runner.activation_evidence(captured / 'run', prep.ARM) == registered['activation'],
            'raw request trace/pager snapshot differs from registered activation')
    require(result['status'] == 'CAPABILITY_PROBE_PASS' and result['returncode'] == 0
            and result['timed_out'] is False and result['shutdown_returncode'] == 0
            and result['inputs_unchanged'] is True and result['binary_unchanged'] is True
            and result['bep']['complete'] is True and result['bep']['success'] is True
            and shutdown['returncode'] == 0 and shutdown['timed_out'] is False, 'run/shutdown did not pass')
    require(admission['arm'] == prep.ARM and admission['bundle_sha256'] == sha(frozen / 'bundle-sha256.json')
            and admission['manifest_sha256'] == members[prep.ARM + '-prepared.json']
            and admission['free_disk_bytes'] >= 40 << 30 and admission['memory_available_bytes'] >= 6 << 30
            and admission['concurrent_native_build_clients_observed'] == [], 'resource admission differs')
    require(sha(command['inventory']) == command['inventory_sha256'], 'sealed source inventory changed')
    inventory = read(command['inventory'])
    expected = {}
    for name, row in inventory.items():
        value = {'kind': row['kind'], 'mode': row['mode_before_readonly']}
        if row['kind'] == 'symlink':
            value['target'] = row['target']
        else:
            value['mode'] &= ~0o222
            if row['kind'] == 'file':
                value.update(size=row['bytes'], sha256=row['sha256'])
        expected[name] = value
    require(read(captured / 'run/sources-before.json') == read(captured / 'run/sources-after.json') == expected,
            'source snapshots differ from sealed inventory')
    oracle = result['output_oracle']
    require(read(captured / 'run/wide-three-behavior/result.json') == oracle
            and oracle['status'] == 'PASS' and oracle['all_executables_unchanged'] is True,
            'producer/behavior oracle differs')
    require(set(oracle['producer']['targets']) == set(oracle['targets']), 'producer target set differs')


def assess(frozen, captured, manifest, registration, members, executables):
    result = read(captured / 'run/result.json')
    registered = read(captured / (prep.ARM + '-registered-result.json'))
    binary = validate_provenance(frozen, registration, manifest)
    validate_raw_binding(frozen, captured, manifest, registration, registered, result, members)
    expected = read(frozen / 'provenance/v5-upstream-assessment.json')['executables']
    targets, producers = result['output_oracle']['targets'], result['output_oracle']['producer']['targets']
    require(set(executables) == set(expected) == set(targets) and len(executables) == 3, 'output set differs')
    root = Path(registration['namespace']) / prep.ARM
    for label, row in executables.items():
        target, producer = targets[label], producers[label]
        source = Path(target['argv'][0])
        require(source.is_relative_to(root / 'base/execroot'), 'output path escapes owned execroot')
        relative = source.relative_to(root / 'base/execroot')
        require(target['status'] == 'PASS' and target['returncode'] == 0 and target['binary_unchanged'] is True
                and target['owned_home_tmp_cwd_unchanged'] is True and target['argv'][1:] == ['version']
                and Path(*relative.parts[1:]).as_posix() == producer['output']
                and producer['uncached_link_producers'] == 1
                and producer['output_digest']['hash'] == target['binary_sha256'] == row['sha256']
                and producer['output_digest']['hashFunctionName'] in ('SHA-256', 'SHA256')
                and str(producer['output_digest']['sizeBytes']) == str(row['bytes']),
                'exact uncached producer/version oracle differs')
        require((row['sha256'], row['bytes']) == (expected[label]['sha256'], expected[label]['bytes'])
                and sha(child(captured, row['file'])) == row['sha256'], 'upstream output bytes differ')
    console = (captured / 'run/console.log').read_text()
    data = telemetry(console, registered['activation']['parsed_action_payload_snapshot'])
    return dict(data, activation=registered['activation'], output_oracle=result['output_oracle'],
                exact_output_equality=True, upstream_assessment_sha256=sha(frozen / 'provenance/v5-upstream-assessment.json'),
                source_revision=binary['revision'], source_snapshot=binary['snapshot'])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--bundle-sha256', required=True)
    args = parser.parse_args()
    frozen = args.bundle.resolve(strict=True)
    require(sha(frozen / 'bundle-sha256.json') == args.bundle_sha256, 'bundle index changed')
    members = read(frozen / 'bundle-sha256.json')['files']
    for name, digest in members.items():
        require(sha(child(frozen, name)) == digest, 'frozen member changed: ' + name)
    require({p.relative_to(frozen).as_posix() for p in frozen.rglob('*') if p.is_file()}
            == set(members) | {'bundle-sha256.json'}, 'frozen membership differs')
    require(sha(__file__) == members['capture_wide_configured_target_census_v1.py'], 'capture helper differs')
    registration = read(frozen / 'registration.json')
    manifest = read(frozen / (prep.ARM + '-prepared.json'))
    require(registration['arm'] == prep.ARM and manifest['protocol_sha256']
            == sha(frozen / 'protocol-registration.json'), 'arm/protocol binding differs')
    validate_mode(registration, read(frozen / 'protocol-registration.json'), manifest,
                  read(frozen / 'provenance/v5-prepared.json'))
    root = Path(registration['namespace']) / prep.ARM
    require(root.resolve(strict=True) == root, 'noncanonical run root')
    destination = frozen.parent / (prep.ARM + '-capture')
    require(not destination.exists(), 'capture already exists')
    files = [(p, Path('run') / p.name) for p in sorted(root.iterdir()) if p.is_file()]
    for name in ('shutdown', 'wide-three-behavior'):
        folder = root / name
        if folder.exists():
            files += [(p, Path('run') / p.relative_to(root)) for p in sorted(folder.rglob('*')) if p.is_file()]
    for name in ('base/server/jvm.out', 'base/java.log', 'base/failure_detail.rawproto', 'base/blaze_oomed'):
        if (root / name).is_file():
            files.append((root / name, Path('run') / name))
    for suffix in ('registered-result.json', 'resource-admission.json'):
        path = frozen.parent / (prep.ARM + '-' + suffix)
        if path.is_file():
            files.append((path, Path(path.name)))
    executables = {}
    unavailable_outputs = []
    result = read(root / 'result.json') if (root / 'result.json').is_file() else {}
    for label, row in result.get('output_oracle', {}).get('targets', {}).items():
        try:
            source = Path(row['argv'][0]).resolve(strict=True)
            require(source.is_relative_to((root / 'base').resolve(strict=True)), 'output outside owned root')
        except (KeyError, IndexError, OSError, ValueError) as error:
            unavailable_outputs.append({'label': label, 'error_type': type(error).__name__})
            continue
        relative = Path('executables') / source.name
        files.append((source, relative))
        executables[label] = {'file': relative.as_posix(), 'sha256': sha(source), 'bytes': source.stat().st_size}
    require(len({str(relative) for _, relative in files}) == len(files), 'duplicate capture member')
    require(shutil.disk_usage(destination.parent).free > sum(p.stat().st_size for p, _ in files) + (2 << 30),
            'not enough space to capture')
    destination.mkdir()
    copied = {}
    for source, relative in files:
        if relative.parts[0] == 'run':
            require(source.resolve(strict=True).is_relative_to(root), 'capture source escapes run root')
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = sha(source)
        shutil.copyfile(source, target)
        require(sha(target) == digest == sha(source), 'artifact changed during capture')
        copied[relative.as_posix()] = {'source': str(source), 'sha256': digest, 'bytes': target.stat().st_size}
    assessment = {'status': FAILED, 'arm': prep.ARM, 'bundle_sha256': args.bundle_sha256,
        'source_revision': registration['source_revision'], 'source_snapshot': registration['source_snapshot'],
        'executables': executables, 'returncode': result.get('returncode'),
        'unavailable_outputs': unavailable_outputs,
        'qualification': 'M3_HOLD', 'performance_claim': False, 'heap_qualification': False,
        'scope': 'One fresh bounded configured-target scalar census with exact historical upstream outputs',
        'limits': ['Declared structural workspace is not total native or process heap',
                   'One run does not establish performance or milestone completion',
                   'Unique first-restored page counts refer to one fresh same-process authority',
                   'Completed shape census is provenance; no survey is enabled in this paging run',
                   'Synchronous cold-read counters are observations, not physical I/O counts']}
    try:
        require(not unavailable_outputs, 'registered outputs are missing or outside owned root')
        assessment.update(assess(frozen, destination, manifest, registration, members, executables))
        assessment['status'] = PASS
    except Exception as error:
        assessment['error'] = type(error).__name__ + ': ' + str(error)
    dump(destination / 'assessment.json', assessment)
    dump(destination / 'capture.json', {'files': copied, 'assessment_sha256': sha(destination / 'assessment.json'),
                                      'script_sha256': sha(__file__)})
    print(json.dumps({'status': assessment['status'], 'files': len(copied),
        'bytes': sum(row['bytes'] for row in copied.values()), 'error': assessment.get('error'), 'qualification': 'M3_HOLD'}))
    return 0 if assessment['status'] == PASS else 1


if __name__ == '__main__':
    raise SystemExit(main())
