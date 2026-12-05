"""Capture one frozen diagnostic run, then check bounded diagnostics and exact v5 output bytes."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import sys

sys.dont_write_bytecode = True
from parse_action_payload_diagnostics_v2 import RUNFILES_VALUE_CLASS, parse_diagnostics

LEGACY_PASS = 'EXACT_OUTPUTS_AND_BOUNDED_DIAGNOSTICS_PASS'
SURVEY_PASS = 'EXACT_OUTPUTS_AND_COMPLETE_SCOPED_RUNFILES_CENSUS_PASS'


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


def validate_mode(registration, protocol, manifest, old):
    from prepare_wide_diagnostics_v1 import survey_protocol, verify_command_changes
    enabled = registration.get('runfiles_shape_survey', False)
    require(type(enabled) is bool, 'invalid survey mode')
    require(manifest['capability_protocol'] == protocol, 'registered protocols differ')
    if enabled:
        require(protocol['protocol_version'] == 'wide-diagnostics-survey-v3'
                and protocol.get('runfiles_shape_survey') == survey_protocol(),
                'survey scope or quotas changed')
    else:
        require('runfiles_shape_survey' not in protocol, 'survey mode disagrees with protocol')
    replacements = [(old['binary'], manifest['binary']),
                    (str(Path(old['run_root']).parent), registration['namespace'])]
    verify_command_changes(old['commands'], manifest['commands'], replacements, enabled)
    return enabled


def diagnostic_evidence(console, snapshot, survey=False):
    diagnostics = parse_diagnostics(console)
    require(all(type(value) is int and 0 <= value <= 2**63-1 for value in snapshot.values()),
            'invalid or overflowing runtime counter')
    require(snapshot['unsupportedValues'] == diagnostics['summary']['records']
            + diagnostics['summary']['omitted'], 'unsupported/diagnostic attempt counts differ')
    evidence = {'diagnostics': diagnostics}
    if survey:
        from parse_runfiles_shape_survey_v3 import parse_survey
        evidence['runfiles_shape_survey'] = parse_survey(console.splitlines())
    return evidence


def require_complete_survey(evidence):
    diagnostics, survey = evidence['diagnostics'], evidence['runfiles_shape_survey']
    require(diagnostics['summary']['omitted'] == 0,
            'v2 omitted records prevent complete rich-value comparison')
    rich_count = sum(row['payload']['rich_class'] == RUNFILES_VALUE_CLASS
                     for row in diagnostics['records'])
    require(survey['summary']['eligible'] == rich_count,
            'v3 eligible count differs from v2 RunfilesArtifactValue records')
    require(survey['status'] == 'COMPLETE_SCOPED_CENSUS',
            'v3 census has no observations, skipped records, or truncated records')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--bundle-sha256', required=True)
    args = parser.parse_args()
    frozen = args.bundle.resolve(strict=True)
    index = frozen / 'bundle-sha256.json'
    require(sha(index) == args.bundle_sha256, 'frozen bundle changed')
    members = read(index)['files']
    for name, digest in members.items():
        path = frozen / name
        require(not Path(name).is_absolute() and '..' not in Path(name).parts
                and path.resolve(strict=True).is_relative_to(frozen)
                and sha(path) == digest, 'frozen member changed: ' + name)
    require(sha(__file__) == members['capture_wide_diagnostics_v1.py'], 'capture helper differs')
    registration = read(frozen / 'registration.json')
    arm = registration['arm']
    require(arm == 'candidate_action_paging_zero', 'unexpected arm')
    manifest = read(frozen / (arm + '-prepared.json'))
    protocol_path = frozen / 'protocol-registration.json'
    require(sha(protocol_path) == manifest['protocol_sha256'], 'protocol binding changed')
    survey = validate_mode(registration, read(protocol_path), manifest,
                           read(frozen / 'provenance/v5-prepared.json'))
    if survey:
        require('parse_runfiles_shape_survey_v3.py' in members, 'survey parser is not frozen')
    root = Path(registration['namespace']) / arm
    require(root.resolve(strict=True) == root, 'noncanonical run root')
    destination = frozen.parent / (arm + '-capture')
    require(not destination.exists(), 'capture already exists')
    registered = read(frozen.parent / (arm + '-registered-result.json'))
    result = read(root / 'result.json')
    require(sha(root / 'result.json') == registered['workload_result_sha256'], 'result binding changed')
    require(result['shutdown_returncode'] == 0 and result['inputs_unchanged']
            and result['binary_unchanged'] and registered['frozen_bundle_unchanged'],
            'run did not preserve source/binary or shut down cleanly')
    files = [(path, Path('run') / path.name) for path in sorted(root.iterdir()) if path.is_file()]
    for name in ('shutdown', 'wide-three-behavior'):
        folder = root / name
        if folder.exists():
            files += [(path, Path('run') / path.relative_to(root))
                      for path in sorted(folder.rglob('*')) if path.is_file()]
    for name in ('base/server/jvm.out', 'base/java.log', 'base/failure_detail.rawproto', 'base/blaze_oomed'):
        if (root / name).is_file():
            files.append((root / name, Path('run') / name))
    for suffix in ('registered-result.json', 'resource-admission.json'):
        path = frozen.parent / (arm + '-' + suffix)
        files.append((path, Path(path.name)))
    executables = {}
    if result['status'] == 'CAPABILITY_PROBE_PASS':
        for label, row in result['output_oracle']['targets'].items():
            source = Path(row['argv'][0]).resolve(strict=True)
            require(source.is_relative_to((root / 'base').resolve(strict=True))
                    and sha(source) == row['binary_sha256'], 'executable changed')
            relative = Path('executables') / source.name
            files.append((source, relative))
            executables[label] = {'file': relative.as_posix(), 'sha256': sha(source),
                                  'bytes': source.stat().st_size}
    require(len({str(relative) for _, relative in files}) == len(files), 'duplicate capture member')
    require(shutil.disk_usage(destination.parent).free > sum(p.stat().st_size for p, _ in files) + (2 << 30),
            'not enough space to capture')
    destination.mkdir()
    captured = {}
    for source, relative in files:
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = sha(source)
        shutil.copyfile(source, target)
        require(sha(target) == digest, 'copied artifact differs')
        captured[relative.as_posix()] = {'source': str(source), 'sha256': digest,
                                        'bytes': target.stat().st_size}
    assessment = {'status': 'DIAGNOSTIC_OR_CAPABILITY_FAILED', 'arm': arm,
        'source_revision': registration['source_revision'], 'source_snapshot': registration['source_snapshot'],
        'returncode': result['returncode'], 'bundle_sha256': args.bundle_sha256,
        'registered_status': registered['status'], 'executables': executables,
        'activation': registered.get('activation'), 'output_oracle': result.get('output_oracle'),
        'qualification': 'M3_HOLD', 'performance_claim': False,
        'scope': 'Single fresh diagnostic/capability observation, with sealed historical upstream byte comparison',
        'limits': ['Diagnostic field/record quotas are explicit; sampled classes do not prove complete closure',
                   'No native graph eviction, cross-page identity, total residency or paired performance claim',
                   'Synchronous cold-read counters are observations, not physical I/O counts']}
    if survey:
        assessment.update(whole_object_closure=False, paging_coverage=False, heap_qualification=False)
        assessment['scope'] += '; opt-in bounded typed runfiles shape census'
        assessment['limits'] += [
            'Finite runfiles paging is off; survey quotas do not increase admission limits',
            'Exact native resolved-wrapper delegate edges are included; other metadata interiors and full native object closure are outside this census']
    try:
        require(registered['status'] == 'REGISTERED_CAPABILITY_PASS'
                and result['status'] == 'CAPABILITY_PROBE_PASS' and result['returncode'] == 0
                and result['bep']['complete'] and result['bep']['success']
                and not result['timed_out'], 'build/oracle did not pass')
        upstream_path = frozen / 'provenance/v5-upstream-assessment.json'
        upstream = read(upstream_path)
        expected = upstream['executables']
        require(set(executables) == set(expected) and len(executables) == 3, 'output set differs')
        require(all((row['sha256'], row['bytes']) == (expected[key]['sha256'], expected[key]['bytes'])
                    for key, row in executables.items()), 'new output bytes differ from upstream')
        snapshot = registered['activation']['parsed_action_payload_snapshot']
        evidence = diagnostic_evidence((destination / 'run/console.log').read_text(), snapshot, survey)
        assessment.update(evidence)
        if survey:
            require_complete_survey(evidence)
        assessment.update(status=SURVEY_PASS if survey else LEGACY_PASS,
                          exact_output_equality=True,
                          upstream_assessment_sha256=sha(upstream_path))
    except Exception as error:
        assessment['error'] = type(error).__name__ + ': ' + str(error)
    dump(destination / 'assessment.json', assessment)
    dump(destination / 'capture.json', {'files': captured,
        'assessment_sha256': sha(destination / 'assessment.json'), 'script_sha256': sha(__file__)})
    print(json.dumps({'status': assessment['status'], 'files': len(captured),
        'bytes': sum(row['bytes'] for row in captured.values()), 'error': assessment.get('error'),
        'qualification': 'M3_HOLD'}))
    return 0 if assessment['status'] in (LEGACY_PASS, SURVEY_PASS) else 1


if __name__ == '__main__':
    raise SystemExit(main())
