"""Capture the separate four-target late-tool run, preserving failures and exact old page-key scope."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import sys


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(path.read_text())


def require(condition, message):
    if not condition:
        raise ValueError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bundle', type=Path, required=True)
    parser.add_argument('--bundle-sha256', required=True)
    args = parser.parse_args()
    frozen = args.bundle.resolve(strict=True)
    sys.path.insert(0, str(frozen))
    import wide_late_tools_v1 as protocol
    registration, fixture = protocol.validate(frozen, args.bundle_sha256)
    root = Path(registration['namespace']) / protocol.ARM
    destination = frozen.parent / 'capture'
    require(not destination.exists(), 'Fresh capture required')
    result = read(root / 'result.json')  # The runner must have fully finalized first.
    require(read(root / 'manifest.json')['registration'] == registration, 'Run registration differs')
    files = [(p, Path('run') / p.name) for p in sorted(root.iterdir()) if p.is_file()]
    for name in ('shutdown', 'wide-three-behavior'):
        folder = root / name
        if folder.exists():
            files += [(p, Path('run') / p.relative_to(root)) for p in sorted(folder.rglob('*')) if p.is_file()]
    for name in ('base/server/jvm.out', 'base/java.log', 'base/failure_detail.rawproto', 'base/blaze_oomed'):
        if (root / name).is_file():
            files.append((root / name, Path('run') / name))
    files.append((frozen.parent / 'resource-admission.json', Path('resource-admission.json')))
    executables = {}
    for label, record in result.get('output_oracle', {}).get('targets', {}).items():
        path = Path(record['argv'][0]).resolve(strict=True)
        require(path.is_relative_to((root / 'base').resolve(strict=True)), 'Executable escapes owned base')
        name = Path('executables') / path.name
        files.append((path, name))
        executables[label] = {'file': name.as_posix(), 'sha256': sha(path), 'bytes': path.stat().st_size}
    marker = None
    marker_error = None
    if len(executables) == 3:
        try:
            oracle = protocol.load('late_capture_oracle', frozen / 'oracle.py')
            marker = oracle.select_outputs(root)[protocol.LATE]
            files.append((marker, Path('executables/verified.txt')))
        except Exception as error:
            marker_error = type(error).__name__ + ': ' + str(error)
    require(len({str(name) for _, name in files}) == len(files), 'Duplicate capture names')
    require(shutil.disk_usage(destination.parent).free >= sum(p.stat().st_size for p, _ in files) + (2 << 30), 'Insufficient evidence space')
    destination.mkdir()
    captured = {}
    for source, relative in files:
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = sha(source)
        shutil.copyfile(source, target)
        require(digest == sha(target) == sha(source), 'Capture source changed')
        captured[relative.as_posix()] = {'source': str(source), 'sha256': digest, 'bytes': target.stat().st_size}
    assessment = {'status': 'LATE_TOOL_CAPTURE_FAILED_OR_INCOMPLETE', 'executables': executables,
                  'bundle_sha256': args.bundle_sha256, 'source_revision': registration['source_revision'],
                  'returncode': result.get('build', {}).get('returncode'),
                  'qualification': 'M3_HOLD', 'performance_claim': False, 'heap_qualification': False,
                  'provider_persistence_claim': False, 'original_three_target_result_changed': False}
    assessment['marker_capture_error'] = marker_error
    try:
        require(result['status'] == 'LATE_TOOL_23_PAGE_RESTORE_CAPABILITY_PASS', 'Registered late-tool gate failed: ' + str(result.get('error')))
        require(result['build']['argv'] == registration['command']['argv']
                and read(root / 'shutdown/result.json')['argv'] == registration['command']['shutdown_argv']
                and result['shutdown_returncode'] == 0, 'Native command or shutdown differs')
        import parse_runfiles_admission_v1 as admission
        import parse_runfiles_page_coverage_v1 as coverage
        console = destination / 'run/console.log'
        with console.open() as stream:
            parsed = coverage.parse_console(stream)
        strict = admission.parse(console.read_text())
        measured = coverage.wide_observation(parsed, strict['record']['measurement'])
        require(measured == result['coverage'] and strict == result['admission_gate'], 'Native page replay differs')
        prior = protocol.WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/page-coverage-observations.json'
        old = read(prior)
        old_keys = {p['native_key'] for p in old['pages']}
        new_keys = {p['native_key'] for p in parsed}
        require(len(old_keys) == len(new_keys) == 23 and old_keys == new_keys,
                'Late consumer native key domain differs from the original 23-page build')
        expected = read(frozen / 'base/provenance/v5-upstream-assessment.json')['executables']
        require(set(executables) == set(expected)
                and all((v['sha256'], v['bytes']) == (expected[k]['sha256'], expected[k]['bytes'])
                        for k, v in executables.items()), 'Historical upstream executable bytes differ')
        require((destination / 'executables/verified.txt').read_bytes() == fixture['expected_extra_output'].encode(), 'Late marker differs')
        assessment.update(status='EXACT_OUTPUTS_AND_SAME_23_NATIVE_KEYS_COLD_RESTORED',
                          coverage=measured, admission_gate=strict,
                          same_original_native_key_domain=True, prior_observation_sha256=sha(prior),
                          extra_native_action='SkyWalkerLateRunfiles',
                          visibility_checks_disabled_for_private_tools=True)
    except Exception as error:
        assessment['error'] = type(error).__name__ + ': ' + str(error)
    protocol.dump(destination / 'assessment.json', assessment)
    protocol.dump(destination / 'capture.json', {'files': captured, 'assessment_sha256': sha(destination / 'assessment.json'),
                                                'capture_helper_sha256': sha(__file__)})
    print(json.dumps({'status': assessment['status'], 'files': len(files),
                      'bytes': sum(v['bytes'] for v in captured.values()), 'error': assessment.get('error'),
                      'qualification': 'M3_HOLD'}))
    return 0 if assessment['status'] == 'EXACT_OUTPUTS_AND_SAME_23_NATIVE_KEYS_COLD_RESTORED' else 1


if __name__ == '__main__':
    raise SystemExit(main())
