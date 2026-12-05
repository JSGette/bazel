"""Separate late-consumer diagnostic: retain original three-target gates and require 23/23 reads."""
import argparse
from copy import deepcopy
import datetime
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
BASE = WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/frozen'
BASE_SHA = '5f44719677cc814250c3007af2217579032da70322fdfdc471b5921b1a155da7'
FIXTURE = WORK / 'results/skywalker-m3-wide-late-tools/fixture-v1'
NAME = '37efb74c-late-tools-v1'
EVIDENCE = WORK / 'results/skywalker-m3-wide-late-tools' / NAME
NAMESPACE = Path('/home/jgett/skywalker-m3-wide-20261114') / NAME
ARM = 'candidate_action_paging_zero'
LATE = '//skywalker_late_tools:verify'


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
        json.dump(value, stream, indent=2)
        stream.write('\n')


def replace_once(source, old, new):
    require(source.count(old) == 1, 'Expected one exact source adaptation')
    return source.replace(old, new)


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def derived_command(original, fixture):
    old_root = Path(original['create_new_directories'][0]).parent
    def relocate(value):
        if isinstance(value, str):
            return value.replace(str(old_root.parent), str(NAMESPACE))
        if isinstance(value, list):
            return [relocate(v) for v in value]
        if isinstance(value, dict):
            return {k: relocate(v) for k, v in value.items()}
        return value
    command = relocate(original)
    source = fixture['source']
    command.update(cwd=source['snapshot'], inventory=source['inventory'],
                   inventory_sha256=source['inventory_sha256'], source_revision=None, git_tree=None,
                   derived_base_revision=fixture['base_revision'], derived_base_tree=fixture['base_git_tree'])
    split = command['argv'].index('--')
    command['argv'].insert(split, '--nocheck_visibility')
    command['argv'].append(LATE)
    return command


def validate_command(registration, original, fixture):
    require(registration['schema'] == 'wide-late-tools-v1'
            and registration['namespace'] == str(NAMESPACE)
            and registration['qualification'] == 'M3_HOLD'
            and registration['performance_claim'] is False
            and registration['build_timeout_seconds'] == 3600
            and registration['minimum_free_bytes'] == 40 << 30
            and registration['minimum_available_memory_bytes'] == 6 << 30,
            'Registered scope or resource envelope differs')
    require(registration['command'] == derived_command(original, fixture), 'Command derivation differs')


def adapted_activation(source):
    source = replace_once(source, '"//cmd/trace-agent:trace-agent"]',
                          '"//cmd/trace-agent:trace-agent", "' + LATE + '"]')
    return replace_once(source, 'ends[0]["subject"] == "targets=3"',
                        'ends[0]["subject"] == "targets=4"')


def adapted_oracle(source):
    source = replace_once(source, 'def select_executables(root):', 'def select_outputs(root):')
    source = replace_once(source, 'labels = list(TARGETS)', 'labels = list(TARGETS) + ["' + LATE + '"]')
    source = replace_once(source, 'if path.name == label.rsplit(":", 1)[1]:',
        'if path.name == ("verified.txt" if label == "' + LATE + '" else label.rsplit(":", 1)[1]):')
    source = replace_once(source, 'if set(result) != set(TARGETS) or len(set(result.values())) != len(TARGETS):',
        'if set(result) != set(TARGETS) | {"' + LATE + '"} or len(set(result.values())) != len(TARGETS) + 1:')
    source = replace_once(source, '\ndef producer_evidence(root, binaries):',
        '\ndef select_executables(root):\n    return {k: v for k, v in select_outputs(root).items() if k in TARGETS}\n\n\ndef producer_evidence(root, binaries):')
    insertion = '''    late = [row for row in rows if row.get("mnemonic") == "SkyWalkerLateRunfiles"]
    if (len(late) != 1 or late[0].get("targetLabel") != "//skywalker_late_tools:verify"
            or not late[0].get("runner") or "cache hit" in late[0]["runner"]
            or late[0].get("cacheHit", False)):
        raise ValueError("Missing exactly one uncached native late-consumer action")
    marker = select_outputs(root)["//skywalker_late_tools:verify"]
    if marker.read_bytes() != b"skywalker-late-tools-v1:23\\n":
        raise ValueError("Late consumer marker differs")
    output = Path(*marker.relative_to((root / "base/execroot").resolve()).parts[1:]).as_posix()
    actual = [item for item in late[0].get("actualOutputs", []) if item.get("path") == output]
    if (len(actual) != 1 or late[0].get("listedOutputs") != [output]
            or actual[0].get("digest", {}).get("hash") != benchmark.sha(marker)
            or int(actual[0]["digest"].get("sizeBytes", -1)) != marker.stat().st_size):
        raise ValueError("Native late-consumer output digest differs")
'''
    return replace_once(source, '    return {"targets": evidence, "uncached_compile_spawns": compiles,',
                        insertion + '    return {"late_consumer": late[0], "targets": evidence, "uncached_compile_spawns": compiles,')


def prepare():
    require(sha(BASE / 'bundle-sha256.json') == BASE_SHA, 'Base bundle differs')
    members = read(BASE / 'bundle-sha256.json')['files']
    require(all(sha(BASE / k) == v for k, v in members.items()), 'Base bytes changed')
    fixture = read(FIXTURE / 'fixture.json')
    require(not EVIDENCE.exists() and not NAMESPACE.exists(), 'Fresh owned paths required')
    require(fixture['target_order'][-1] == LATE and len(fixture['exec_tools']) == 20
            and len(fixture['target_tools']) == 3, 'Fixture target domain differs')
    sys.path.insert(0, str(BASE / 'skywalker/scripts/skywalker'))
    import workload_commands
    workload_commands.verify_snapshot(fixture['source'])
    frozen = EVIDENCE / 'frozen'
    frozen.mkdir(parents=True)
    shutil.copytree(BASE, frozen / 'base')
    shutil.copyfile(FIXTURE / 'fixture.json', frozen / 'fixture.json')
    shutil.copyfile(Path(__file__), frozen / 'wide_late_tools_v1.py')
    for name in ('parse_runfiles_page_coverage_v1.py', 'test_parse_runfiles_page_coverage_v1.py',
                 'test_wide_late_tools_v1.py'):
        shutil.copyfile(WORK / name, frozen / name)
    (frozen / 'activation.py').write_text(adapted_activation((BASE / 'run_verified_wide_configured_target_census_v1.py').read_text()))
    (frozen / 'oracle.py').write_text(adapted_oracle((BASE / 'skywalker/scripts/skywalker/m3_wide_three.py').read_text()))
    original = read(BASE / (ARM + '-prepared.json'))
    registration = {'schema': 'wide-late-tools-v1', 'base_bundle_sha256': BASE_SHA,
        'fixture_sha256': sha(FIXTURE / 'fixture.json'), 'command': derived_command(original['commands'][0], fixture),
        'binary_sha256': original['binary_sha256'], 'namespace': str(NAMESPACE),
        'source_revision': original['candidate_commit'], 'native_validation_snapshot': 'paging230',
        'build_timeout_seconds': 3600, 'minimum_free_bytes': 40 << 30, 'minimum_available_memory_bytes': 6 << 30,
        'qualification': 'M3_HOLD', 'performance_claim': False,
        'gates': ['Exact unchanged three upstream executable bytes and native version behavior',
                  'One additional uncached native tool consumer, reached after the first three target windows',
                  'Exactly 23 rich publications and distinct first-restored pages; all metadata bindings complete',
                  'Zero ordinary unsupported, failure, synchronous-cold or cleanup-debt counters',
                  'Complete fresh configured-target scalar census with zero omission'],
        'limits': ['Separate additive four-target diagnostic; original three-target 18/23 result is unchanged',
                   'Visibility checks disabled explicitly for private build-tool inputs',
                   'No cross-process identity, provider persistence, whole-heap or performance qualification']}
    dump(frozen / 'registration.json', registration)
    dump(frozen / 'bundle.json', {p.relative_to(frozen).as_posix(): sha(p)
         for p in sorted(frozen.rglob('*')) if p.is_file()})
    print(json.dumps({'status': 'PREPARED_NOT_EXECUTED', 'bundle': str(frozen),
                      'bundle_sha256': sha(frozen / 'bundle.json')}))


def validate(frozen, digest):
    require(sha(frozen / 'bundle.json') == digest, 'Bundle index changed')
    members = read(frozen / 'bundle.json')
    require({p.relative_to(frozen).as_posix() for p in frozen.rglob('*') if p.is_file()}
            == set(members) | {'bundle.json'}, 'Bundle membership differs')
    require(all(sha(frozen / k) == v for k, v in members.items()), 'Frozen bytes changed')
    prior, fixture, registration = frozen / 'base', read(frozen / 'fixture.json'), read(frozen / 'registration.json')
    require(sha(prior / 'bundle-sha256.json') == registration['base_bundle_sha256'] == BASE_SHA,
            'Base provenance differs')
    require(sha(frozen / 'fixture.json') == registration['fixture_sha256'], 'Fixture binding differs')
    original = read(prior / (ARM + '-prepared.json'))
    validate_command(registration, original['commands'][0], fixture)
    require(sha(registration['command']['argv'][0]) == registration['binary_sha256'] == original['binary_sha256'], 'Binary changed')
    require((frozen / 'activation.py').read_text() == adapted_activation((prior / 'run_verified_wide_configured_target_census_v1.py').read_text())
            and (frozen / 'oracle.py').read_text() == adapted_oracle((prior / 'skywalker/scripts/skywalker/m3_wide_three.py').read_text()), 'Oracle adaptation differs')
    sys.path[:0] = [str(frozen), str(prior), str(prior / 'skywalker/scripts/skywalker')]
    import workload_commands
    import capture_wide_configured_target_census_v1 as census
    census.validate_provenance(prior, read(prior / 'registration.json'), original)
    workload_commands.verify_snapshot(fixture['source'])
    return registration, fixture


def run(frozen, digest):
    registration, fixture = validate(frozen, digest)
    import benchmark
    import capture_wide_configured_target_census_v1 as census
    import parse_runfiles_admission_v1 as admission
    import parse_runfiles_page_coverage_v1 as coverage
    activation, oracle = load('late_activation', frozen / 'activation.py'), load('late_oracle', frozen / 'oracle.py')
    command = registration['command']
    root = Path(command['create_new_directories'][0]).parent
    require(root == NAMESPACE / ARM and root.parent.parent.resolve(strict=True) == root.parent.parent
            and not root.parent.exists(), 'Fresh canonical run namespace required')
    disk = shutil.disk_usage(root.parent.parent)
    memory = dict(line.split(':', 1) for line in Path('/proc/meminfo').read_text().splitlines())
    available = int(memory['MemAvailable'].split()[0]) * 1024
    require(disk.free >= registration['minimum_free_bytes'] and available >= registration['minimum_available_memory_bytes'], 'Resource floor not met')
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / 'cmdline').read_bytes().split(b'\0')
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        require(not (any(x in (b'build', b'test') for x in argv) and any(x.startswith(b'--output_base=') for x in argv)), 'Concurrent native build/test client')
    dump(frozen.parent / 'resource-admission.json', {'utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
         'free_bytes': disk.free, 'available_memory_bytes': available, 'hard_cgroups': False, 'bundle_sha256': digest})
    root.mkdir(parents=True)
    for path in command['create_new_directories']:
        Path(path).mkdir()
    env = {k: os.environ[k] for k in benchmark.SAFE_ENV if k in os.environ}
    env.update(command['environment'])
    before = benchmark.snapshot(command['cwd'])
    dump(root / 'manifest.json', {'registration': registration, 'bundle_sha256': digest, 'environment': env})
    dump(root / 'sources-before.json', before)
    result = {'status': 'LATE_TOOL_RESTORE_FAILED_OR_INCOMPLETE', 'qualification': 'M3_HOLD', 'performance_claim': False}
    try:
        result['build'] = benchmark.execute(command['argv'], command['cwd'], env, root, 3600, str(root / 'base'), 0.5)
        require(result['build']['returncode'] == 0, 'Native build failed')
        result['activation'] = activation.activation_evidence(root, ARM)
        order = [x['subject'] for x in result['activation']['trace_events'] if x['event'] == 'target_admitted']
        require(order == fixture['target_order'], 'Late consumer was not admitted last')
        result['output_oracle'] = oracle.inspect(root, env)
        require(result['output_oracle']['status'] == 'PASS', 'Native producer/version/late-marker oracle failed')
        expected = read(frozen / 'base/provenance/v5-upstream-assessment.json')['executables']
        binaries = oracle.select_executables(root)
        require(all(sha(path) == expected[label]['sha256'] and path.stat().st_size == expected[label]['bytes']
                    for label, path in binaries.items()), 'Original three upstream output bytes differ')
        console = (root / 'console.log').read_text()
        result['telemetry'] = census.telemetry(console, result['activation']['parsed_action_payload_snapshot'])
        result['admission_gate'] = admission.parse(console)  # Unchanged strict 23/23 gate.
        with (root / 'console.log').open() as stream:
            result['coverage'] = coverage.wide_observation(coverage.parse_console(stream), result['admission_gate']['record']['measurement'])
        require(result['coverage']['cold_restore_coverage_complete'], 'Not all pages restored')
        result['checks_passed'] = True
    except Exception as error:
        result['error'] = type(error).__name__ + ': ' + str(error)
    finally:
        shutdown = root / 'shutdown'
        shutdown.mkdir()
        try:
            require(sha(command['argv'][0]) == registration['binary_sha256'], 'Binary changed before shutdown')
            stopped = benchmark.execute(command['shutdown_argv'], command['cwd'], env, shutdown, 60, str(root / 'base'), 0.5)
            dump(shutdown / 'result.json', stopped)
            result['shutdown_returncode'] = stopped['returncode']
            require(stopped['returncode'] == 0, 'Shutdown failed')
            after = benchmark.snapshot(command['cwd'])
            dump(root / 'sources-after.json', after)
            require(before == after, 'Derived workspace changed')
            validate(frozen, digest)
            if result.get('checks_passed'):
                result['status'] = 'LATE_TOOL_23_PAGE_RESTORE_CAPABILITY_PASS'
        except Exception as error:
            result['cleanup_or_provenance_error'] = type(error).__name__ + ': ' + str(error)
        dump(root / 'result.json', result)
    print(json.dumps({'status': result['status'], 'error': result.get('error'), 'qualification': 'M3_HOLD'}))
    return result['status'] == 'LATE_TOOL_23_PAGE_RESTORE_CAPABILITY_PASS'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('prepare', 'check', 'run'))
    parser.add_argument('--bundle', type=Path)
    parser.add_argument('--bundle-sha256')
    args = parser.parse_args()
    if args.mode == 'prepare':
        prepare()
    elif args.mode == 'check':
        validate(args.bundle, args.bundle_sha256)
        print('Frozen late-tool registration verified; no workload executed')
    else:
        return 0 if run(args.bundle, args.bundle_sha256) else 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
