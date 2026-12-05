"""Record the pinned six-cell edit capability matrix; never execute a workload.

Version 2 validates unopened source-inventory keys lexically; all evidence proofs remain.
Only main() writes status. Captured evidence is replayed without the original mutable
build/cache/source roots, so the recorder remains usable after an authorized purge.
"""
import argparse
from copy import deepcopy
from datetime import datetime
import hashlib
import json
import math
import os
from pathlib import Path
import re
import sys
import tempfile

import update_invocation_status as proof

NAME = 'd7265b43-v1'
BUNDLE = '62f549a9da1e10b277c8670dd5aea7a6007f5f7230b4415b1e1817aa05faba65'
REGISTRATION = '34fe602c1086170e5fbcd1dec9b23df5a3c9589a3cbe25b0b4b465a984094ab2'
HELPERS = {
    'run_normalizer_edits_matrix.py': '26aa1ce8f82516e5bcff53f010dcccb0ae1b24aad52495dd589436c2594b350e',
    'capture_normalizer_edits.py': '1c529135fc1efbbc5e055afa550a3f560f975de197bd435b9ee4662c8032354f',
    'prepare_normalizer_edits.py': '764b56fa3342450e93b7d73e56109ea244901e24a60175a0406f545b4722bf6d',
    'prepare_normalizer_reuse.py': '33aacdab119b434fe437af884356208a4dba58115b1f693060f6af821c13be55',
    'capture_normalizer_f862_v3.py': '04743114613b9e6ec1a986066e9f78c400f8865534cc4cf1c162cae146a0c52c',
}
ORDER = ['local-upstream', 'shared-upstream', 'local-candidate', 'shared-candidate',
         'local-candidate_action_paging_zero', 'shared-candidate_action_paging_zero']
KEY = 'normalizer_source_shared_edits'
require = proof.require


class Evidence:
    """Remember file bytes and absence observations for the final status-write fence."""
    def __init__(self):
        self.files = {}
        self.absent = set()
        self.trees = {}

    def exists(self, path):
        if path.exists():
            require(not path.is_symlink(), 'Symlink evidence: ' + str(path))
            return True
        require(not path.is_symlink(), 'Dangling evidence symlink')
        self.absent.add(path)
        return False

    def pin(self, path, expected=None):
        require(path.is_file() and not path.is_symlink(), 'Missing/nonregular evidence: ' + str(path))
        digest = hashlib.sha256()
        length = 0
        with path.open('rb') as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b''):
                length += len(block)
                digest.update(block)
        value = {'sha256': digest.hexdigest(), 'bytes': length}
        require(expected is None or value['sha256'] == expected, 'Evidence digest differs: ' + str(path))
        require(path not in self.files or self.files[path] == value, 'Evidence changed during recording')
        self.files[path] = value
        return value

    def read(self, path, expected=None):
        pin = self.pin(path, expected)
        raw = path.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == pin['sha256'], 'JSON changed during read')
        return json.loads(raw)

    def reference(self, path):
        return {'path': proof.link(path), **self.pin(path)}

    def tree(self, directory):
        files = set()
        require(not directory.is_symlink(), 'Evidence directory is a symlink')
        for path in directory.rglob('*'):
            require(not path.is_symlink(), 'Evidence member is a symlink')
            if path.is_file():
                files.add(path.relative_to(directory).as_posix())
        require(directory not in self.trees or files == self.trees[directory], 'Evidence membership changed')
        self.trees[directory] = files
        return files

    def fence(self):
        require(all(not path.exists() and not path.is_symlink() for path in self.absent),
                'Previously absent evidence appeared; retry recording')
        for path, pin in tuple(self.files.items()):
            require(self.pin(path) == pin, 'Evidence changed before status write')
        for directory in tuple(self.trees):
            self.tree(directory)


def validate_matrix(matrix, evidence, matrix_sha):
    require(re.fullmatch('[0-9a-f]{64}', matrix_sha or '') is not None, 'Explicit matrix SHA256 required')
    require(matrix['order'] == ORDER and matrix['attempts_each'] == 1
            and matrix['serial'] is True and matrix['stop_on_failure'] is True
            and matrix['registration_sha256'] == REGISTRATION and matrix['bundle_sha256'] == BUNDLE
            and matrix['qualification'] == 'M3_HOLD' and matrix['performance_claim'] is False,
            'Matrix protocol differs')
    require(matrix['helpers'] == {name: {'path': str(evidence.parents[2] / name), 'sha256': sha}
                                  for name, sha in HELPERS.items()}, 'Matrix helper binding differs')


def validate_command(command, case, evidence, matrix_sha, oracle_sha=None):
    frozen = evidence / 'frozen'
    argv = command['argv']
    require(isinstance(argv, list) and argv and Path(argv[0]).is_absolute(), 'Invalid launcher Python')
    expected = [argv[0], '-B', str(frozen / 'm3_normalizer_edits.py'), 'run',
                '--manifest', str(frozen / 'registration.json'), '--sha256', REGISTRATION, '--case', case]
    if not case.endswith('-upstream'):
        require(oracle_sha is not None, 'Candidate command before authenticated upstream seal')
        expected += ['--upstream-oracle', str(evidence / 'upstream-oracle.json'),
                     '--upstream-oracle-sha256', oracle_sha]
    require(argv == expected and command['case'] == case
            and command['matrix_registration_sha256'] == matrix_sha, 'Recorded command differs')
    require(all(type(command.get(field)) is int for field in ('runner_returncode', 'capture_returncode')),
            'Missing process return codes')
    start, end = (datetime.fromisoformat(command[field]) for field in ('started_at_utc', 'finished_at_utc'))
    require(start.tzinfo is not None and end.tzinfo is not None and start <= end, 'Invalid command interval')
    return start, end


def captured_behavior(edits, directory, original, baseline):
    """Validate original absolute probe argv, but read retained bytes; never execute."""
    probe = directory / 'behavior'
    for name, argv in edits.behavior_commands(original).items():
        require(edits.read(probe / (name + '-process.json')) == {'argv': argv, 'returncode': 0},
                'Captured behavior command differs')
        require((probe / (name + '.stderr')).read_bytes() == b'', 'Captured behavior stderr')
        expected = b'' if name == 'normalizer' else ('File generated at ' + str(original / 'behavior/schema.json') + '\n').encode()
        require((probe / (name + '.stdout')).read_bytes() == expected, 'Captured behavior stdout differs')
    require((probe / 'switch.yaml').read_bytes() == edits.helpers().m3_normalizer.INPUT
            and sorted(path.name for path in (probe / 'normalized').iterdir()) == ['switch.json'],
            'Captured behavior input/output differs')
    value = {'normalizer': edits.read(probe / 'normalized/switch.json'), 'schema': edits.read(probe / 'schema.json')}
    if directory.name == 'baseline':
        require(value == baseline, 'Captured baseline behavior differs')
    return {'value': value, 'normalizer_sha256': edits.sha(probe / 'normalized/switch.json'),
            'schema_sha256': edits.sha(probe / 'schema.json')}


def replay_phase(edits, root, directory, arm, baseline):
    outputs = edits.outputs(root, directory, replay=True)
    actions = edits.actions(directory / 'execution.json')
    for label, output in outputs.items():
        producers = [row for row in actions if row['identity'][:2] == ['GoLink', label]]
        require(len(producers) <= 1 and (directory.name != 'baseline' or len(producers) == 1),
                'Captured executable producer count differs')
        if producers:
            require(output['path'] in producers[0]['identity'][2], 'Captured link output differs')
            produced = [item for item in producers[0]['actual_outputs'] if item['path'] == output['path']]
            require(len(produced) == 1 and produced[0]['digest']['hash'] == output['sha256']
                    and edits.reuse.integer(produced[0]['digest']['sizeBytes']) == output['bytes'],
                    'Captured link producer digest differs')
    return {'outputs': outputs, 'actions': actions, 'metrics': edits.reuse.build_metrics(directory / 'bep.jsonl'),
            'activation': edits.activation(directory, arm),
            'behavior': captured_behavior(edits, directory, root / directory.name, baseline)}


def validate_inventory_key(name):
    """Validate an unopened inventory dictionary key without consulting the filesystem.

    Captured inventory names describe the original source, not files under the capture's
    run directory. Actual evidence paths still pass through proof.child when opened.
    Keep these keys in one strict, normalized POSIX-relative spelling; never normalize
    an unsafe or ambiguous spelling into an accepted key.
    """
    require(type(name) is str and bool(name) and '\0' not in name and '\\' not in name,
            'Unsafe source inventory key')
    require(re.match(r'^[A-Za-z]:', name) is None
            and all(part not in ('', '.', '..') for part in name.split('/')),
            'Unsafe source inventory key')
    return name


def replay_pass(edits, directory, manifest, result, recorded, index):
    case = result['case']
    kind, arm = edits.case_parts(case)
    root = Path(manifest['namespace']) / case
    selected = manifest['upstream'] if arm == 'upstream' else manifest['candidate']
    commands = {phase: edits.phase_command(manifest['base_command'], root, arm, phase, selected['binary'])
                for phase in edits.PHASES}
    require(recorded['commands'] == commands and result['kind'] == kind
            and result['manifest_sha256'] == edits.manifest_digest(manifest)
            and result.get('checks_passed') is True and result.get('cleanup_passed') is True
            and not result.get('error') and not result.get('cleanup_error'), 'Passing case binding differs')
    run = directory / 'run'
    raw_index = edits.read(run / 'evidence.json')
    require(raw_index == edits.evidence_files(run) and result['evidence_sha256'] == edits.sha(run / 'evidence.json'),
            'Captured raw evidence index differs')
    identities, metrics, phases = [], [], {}
    cache_ids = None
    source_id = edits.read(run / 'inventories/source-view.json')
    for phase in edits.PHASES:
        native = edits.read(run / phase / 'native-result.json')
        require(native['argv'] == commands[phase]['argv'] and native['cwd'] == str(root / 'source')
                and native['instance']['binary_sha256'] == selected['binary_sha256'], 'Native command/source/binary differs')
        identities.append(edits.reuse.server_identity(native, root / 'base'))
        phases[phase] = replay_phase(edits, root, run / phase, arm, manifest['baseline_behavior'])
        require(phases[phase] == result['phases'][phase], 'Captured phase assessment differs')
        metrics.append(phases[phase]['metrics'])
        current = edits.read(run / phase / 'cache-identities.json')
        require(cache_ids is None or cache_ids == current, 'Cache identity changed within cell')
        cache_ids = current
        require(edits.read(run / phase / 'source-view.json') == source_id, 'Source view changed within cell')
        require((run / phase / 'profile.json.gz').stat().st_size > 0, 'Missing native profile')
    edits.check_sequence(identities, metrics)
    original = directory / 'provenance/original-source-inventory.json'
    require(index['files']['provenance/original-source-inventory.json']['sha256']
            == manifest['base_command']['inventory_sha256'], 'Original source inventory differs')
    expected = {}
    for name, row in edits.read(original).items():
        validate_inventory_key(name)
        value = {'kind': row['kind'], 'mode': row['mode_before_readonly']}
        if row['kind'] == 'symlink':
            value['target'] = row['target']
        else:
            value['mode'] &= ~0o222
            if row['kind'] == 'file':
                value.update(size=row['bytes'], sha256=row['sha256'])
        expected[name] = value
    before, after = (edits.read(run / 'inventories' / (phase + '.json')) for phase in ('baseline', 'edited'))
    require(before == expected and edits.inventory_delta(before, after, kind) == result['source_delta']
            and edits.read(run / 'inventories/final.json') == after, 'Captured source delta differs')
    patched = directory / 'provenance/edited-source' / Path(edits.PATCHES[kind]['path']).name
    require(edits.sha(patched) == edits.PATCHES[kind]['edited_sha256'], 'Retained patched source differs')
    shutdown = edits.read(run / 'final-shutdown/native-result.json')
    boundary = edits.read(run / 'final-shutdown/daemon-boundary.json')
    require(shutdown['returncode'] == 0 and shutdown['timed_out'] is False and not shutdown.get('accounting_errors')
            and shutdown['argv'] == commands['baseline']['shutdown_argv']
            and shutdown['instance']['binary_sha256'] == selected['binary_sha256']
            and boundary['old_identity_gone'] is True
            and (boundary['server'] is None or boundary['server'].get('status') == 'stale'), 'Captured shutdown differs')
    lifecycle = result['lifecycle']
    require(all(type(lifecycle.get(name)) in (int, float) and math.isfinite(lifecycle[name]) and lifecycle[name] >= 0
                for name in ('wall_seconds', 'harness_process_cpu_seconds')), 'Invalid lifecycle accounting')
    require(all(type(span['start_ns']) is int and type(span['end_ns']) is int
                and 0 <= span['start_ns'] <= span['end_ns'] <= lifecycle['wall_seconds'] * 1e9
                for span in result['costs']), 'Cost span escapes lifecycle')
    require(edits.differential(phases, kind) == result['differential'], 'Captured differential differs')
    return identities


def capture_case(check, evidence, case, manifest, bundle, edits):
    directory = evidence / (case + '-capture')
    index_path = directory / 'capture.json'
    if not check.exists(index_path):
        # A directory without its final index is not a sealed capture, even if its assessment says PASS.
        if check.exists(directory):
            observed = {name: check.pin(proof.child(directory, name)) for name in sorted(check.tree(directory))}
            return {'case': case, 'status': 'UNSEALED_CAPTURE', 'unsealed_files': observed,
                    'scope': 'Observed incomplete capture bytes only; no captured assessment is accepted.'}
        return {'case': case, 'status': 'NO_CAPTURE'}
    index = check.read(index_path)
    require(index['qualification'] == 'M3_HOLD' and index['performance_claim'] is False, 'Capture qualification differs')
    require(check.tree(directory) == set(index['files']) | {'capture.json', 'assessment.json'},
            'Capture index membership differs')
    for relative, pin in index['files'].items():
        actual = check.pin(proof.child(directory, relative), pin['sha256'])
        require(actual['bytes'] == pin['bytes'], 'Captured length differs')
    assessment_path = directory / 'assessment.json'
    assessment = check.read(assessment_path, index['assessment_sha256'])
    require(assessment['case'] == case and assessment['qualification'] == 'M3_HOLD'
            and assessment['performance_claim'] is False and assessment['frozen_bundle_sha256'] == BUNDLE
            and assessment['frozen_bundle'] == str(evidence / 'frozen')
            and assessment['source_current_binary_or_m3_promotion'] is False, 'Assessment identity differs')
    for name, sha in HELPERS.items():
        if name != 'run_normalizer_edits_matrix.py':
            require(index['files'][name]['sha256'] == sha, 'Captured helper differs')
    for name, sha in bundle['files'].items():
        require(index['files']['registration/' + name]['sha256'] == sha, 'Captured frozen bundle differs')
    require(index['files']['registration/bundle-sha256.json']['sha256'] == BUNDLE, 'Captured bundle index differs')
    require(check.read(directory / 'registration/registration.json') == manifest, 'Captured registration differs')
    recorded = check.read(directory / 'run/manifest.json')
    result = check.read(directory / 'run/result.json')
    require(recorded['manifest'] == manifest and recorded['case'] == result['case'] == case
            and recorded['registration'] == {'path': str(evidence / 'frozen/registration.json'), 'sha256': REGISTRATION}
            and result['status'] in (edits.PASS, 'FAILED_OR_INCOMPLETE')
            and result['qualification'] == 'M3_HOLD' and result['performance_claim'] is False,
            'Captured run binding differs')
    for field in ('status', 'source_delta', 'differential', 'lifecycle', 'error', 'cleanup_error'):
        require(assessment.get(field) == result.get(field), 'Assessment/result differs: ' + field)
    artifacts = {phase: {label: {'sha256': output['sha256'], 'bytes': output['bytes'],
                                 'file': 'run/' + phase + '/executables/' + edits.BASENAMES[label]}
                         for label, output in value.get('outputs', {}).items()}
                 for phase, value in result.get('phases', {}).items()}
    require(artifacts == assessment['artifacts'], 'Artifact assessment differs')
    for phase in artifacts.values():
        for artifact in phase.values():
            require(index['files'][artifact['file']]['sha256'] == artifact['sha256']
                    and index['files'][artifact['file']]['bytes'] == artifact['bytes'], 'Artifact pin differs')
    identities = replay_pass(edits, directory, manifest, result, recorded, index) if result['status'] == edits.PASS else None
    return {'case': case, 'status': result['status'], 'artifacts': artifacts,
            'differential': result.get('differential'), 'source_delta': result.get('source_delta'),
            'lifecycle': result.get('lifecycle'), 'cost_scope': result.get('cost_scope'),
            'daemon_identities': identities, 'error': result.get('error'), 'cleanup_error': result.get('cleanup_error'),
            'assessment': check.reference(assessment_path), 'capture': check.reference(index_path),
            'result': check.reference(directory / 'run/result.json'),
            'evidence': check.reference(directory / 'run/evidence.json') if (directory / 'run/evidence.json').exists() else None,
            'upstream_oracle': recorded.get('upstream_oracle')}


def verify_oracle(value, manifest, rows, edits):
    require(value['schema'] == edits.SCHEMA and value['status'] == 'UPSTREAM_DIFFERENTIAL_SEALED'
            and value['manifest_sha256'] == edits.manifest_digest(manifest)
            and value['qualification'] == 'M3_HOLD' and value['performance_claim'] is False
            and set(value['cases']) == {'local', 'shared'}, 'Upstream seal binding differs')
    for kind in ('local', 'shared'):
        row = rows[kind + '-upstream']
        require(row['status'] == edits.PASS and row.get('accepted_pass') is True, 'Upstream is not a completed captured pass')
        require(value['cases'][kind] == {'root': str(Path(manifest['namespace']) / (kind + '-upstream')),
                'result_sha256': row['result']['sha256'], 'evidence_sha256': row['evidence']['sha256'],
                'differential': row['differential']}, 'Upstream seal differs from retained upstream capture')


def build_entry(evidence, matrix_sha):
    check = Evidence()
    frozen = evidence / 'frozen'
    bundle = check.read(frozen / 'bundle-sha256.json', BUNDLE)
    for name, sha in bundle['files'].items():
        check.pin(proof.child(frozen, name), sha)
    manifest = check.read(frozen / 'registration.json', REGISTRATION)
    require(set(manifest['cases']) == set(ORDER) and len(manifest['cases']) == 6, 'Registered cases differ')
    matrix_path = evidence / 'matrix-v1.json'
    matrix = check.read(matrix_path, matrix_sha)
    validate_matrix(matrix, evidence, matrix_sha)
    for name, sha in HELPERS.items():
        check.pin(evidence.parents[2] / name, sha)
    # Import only after every reviewed helper and frozen runtime file has been authenticated.
    import capture_normalizer_edits as capture
    edits = capture.load_runtime(frozen)
    require(edits.runtime_hashes() == manifest['runtime_files'], 'Frozen runtime set differs')
    rows, previous_end, stopped, interpreter = {}, None, False, None
    oracle, oracle_sha, seal = None, None, None
    for position, case in enumerate(ORDER):
        if position == 2:
            seal_path = evidence / 'upstream-seal-command.json'
            if check.exists(seal_path):
                require(not stopped, 'Upstream seal follows an incomplete or failed case')
                seal = check.read(seal_path)
                require(seal['matrix_registration_sha256'] == matrix_sha and type(seal['returncode']) is int
                        and seal['argv'] == [interpreter, '-B', str(frozen / 'm3_normalizer_edits.py'), 'seal-upstream',
                            '--manifest', str(frozen / 'registration.json'), '--sha256', REGISTRATION,
                            '--output', str(evidence / 'upstream-oracle.json')], 'Upstream seal command differs')
                if seal['returncode'] == 0:
                    oracle_sha = seal['oracle_sha256']
                    require(isinstance(oracle_sha, str) and re.fullmatch('[0-9a-f]{64}', oracle_sha) is not None,
                            'Successful upstream seal has no exact digest')
                    oracle = check.read(evidence / 'upstream-oracle.json', oracle_sha)
                    verify_oracle(oracle, manifest, rows, edits)
                else:
                    stopped = True
                    if check.exists(evidence / 'upstream-oracle.json'):
                        check.pin(evidence / 'upstream-oracle.json', seal['oracle_sha256'])
            elif check.exists(evidence / 'upstream-oracle.json'):
                # Seal subprocess may have completed before its launcher record was written.
                check.pin(evidence / 'upstream-oracle.json')
        row = capture_case(check, evidence, case, manifest, bundle, edits)
        command_path = evidence / (case + '-command.json')
        command = check.read(command_path) if check.exists(command_path) else None
        present = command is not None or row['status'] != 'NO_CAPTURE'
        require(not (stopped and present), 'Evidence follows an incomplete/failed launcher prefix')
        row['accepted_pass'] = False
        if command is not None:
            start, end = validate_command(command, case, evidence, matrix_sha, oracle_sha)
            require(previous_end is None or previous_end <= start, 'Serial command intervals overlap')
            require(interpreter is None or interpreter == command['argv'][0], 'Launcher interpreter changed')
            interpreter, previous_end = command['argv'][0], end
            row['command'] = check.reference(command_path)
            row['runner_returncode'], row['capture_returncode'] = command['runner_returncode'], command['capture_returncode']
            row['accepted_pass'] = row['status'] == edits.PASS and command['runner_returncode'] == command['capture_returncode'] == 0
            if row['status'] == edits.PASS:
                require(command['runner_returncode'] == 0, 'PASS result contradicts runner failure')
            if row['status'] == 'NO_CAPTURE':
                row['status'] = 'COMMAND_FINISHED_WITHOUT_CAPTURE'
        elif row['status'] == 'NO_CAPTURE':
            row['status'] = 'NOT_ATTEMPTED'
        else:
            row['launcher_completion_missing'] = True
        if position >= 2 and present:
            require(oracle is not None, 'Candidate evidence before authenticated upstream seal')
            if 'result' in row:
                require(row['upstream_oracle'] == {'path': str(evidence / 'upstream-oracle.json'), 'sha256': oracle_sha},
                        'Candidate upstream reference differs')
                check.pin(evidence / (case + '-capture/provenance/upstream-oracle.json'), oracle_sha)
                if row['status'] == edits.PASS:
                    require(row['differential'] == oracle['cases'][case.split('-', 1)[0]]['differential'],
                            'Candidate differs from sealed upstream differential')
        rows[case] = row
        stopped = stopped or not row['accepted_pass']
    passed = sum(row['accepted_pass'] for row in rows.values())
    entry = {'status': 'FINITE_TOPLEVEL_EDIT_MATRIX_PASS' if passed == 6 else 'PARTIAL_EDIT_EVIDENCE',
        'registration': check.reference(frozen / 'registration.json'), 'bundle': check.reference(frozen / 'bundle-sha256.json'),
        'candidate': manifest['candidate'], 'upstream': manifest['upstream'], 'runtime_files': manifest['runtime_files'],
        'matrix': check.reference(matrix_path), 'helpers': matrix['helpers'], 'cases': list(rows.values()),
        'upstream_seal_command': check.reference(evidence / 'upstream-seal-command.json') if seal is not None else None,
        'upstream_oracle': check.reference(evidence / 'upstream-oracle.json') if oracle is not None else None,
        'passed_cases': passed, 'required_cases': 6, 'qualification': 'M3_HOLD', 'performance_claim': False,
        'limits': [
            'One observation per mutation/arm cell, toplevel outputs only; no statistical performance or M3 promotion.',
            'Each cell owns one stable nonhardlinked source copy and an independent immutable baseline cache clone. Only its registered file changes; original source is unchanged. Candidates never seed from upstream mutant state.',
            'The seed covers sixteen normalizer spawn fingerprints. The expanded two-target baseline is observed anew; no claim that all baseline actions are cache hits.',
            'Local edit changes the normalizer; shared edit changes the real profile library consumed by normalizer and schema binaries. Baseline, edited, and edited-noop builds retain one daemon and source path within each cell.',
            'Both upstream differential captures are sealed before candidate invocation. Exact action/output/behavior comparison is capability evidence, not semantic graph persistence or concurrent producer deduplication.',
            'Lifecycle wall time and harness process CPU include admission, copying, inventories, mutation, native waits, behavior, shutdown and evidence indexing. Child/native CPU is separate; final result serialization, capture and this recorder are outside that envelope. Named spans are a partial breakdown, not additive whole-build CPU or isolated publication timing.',
            'Minimal-output behavior, full closure identity, transitive native heap, wider workload parity and remaining M0-M3 gates remain unqualified.',
            'Evidence belongs only to the pinned executable/source proof; later source or packaged binaries do not inherit it.',
            'A missing capture or launcher record is incomplete evidence, not proof that a native invocation never started.'],
    }
    check.fence()
    return entry, check


def merged_status(status, entry):
    result = deepcopy(status)
    result['post_checkpoint_prototypes'][KEY] = deepcopy(entry)
    result['latest_evidence'][KEY] = entry['registration']['path']
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('name', choices=[NAME])
    parser.add_argument('--matrix-sha256', required=True)
    args = parser.parse_args()
    require(__debug__ and sys.platform == 'linux', 'Ordinary Linux Python required')
    evidence = proof.WORK / 'results/skywalker-m3-normalizer-edits' / args.name
    before = proof.STATUS.read_bytes()
    entry, check = build_entry(evidence, args.matrix_sha256)
    status = merged_status(json.loads(before), entry)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
                prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
            temporary = Path(stream.name)
            json.dump(status, stream, indent=2)
            stream.write('\n')
        check.fence()
        require(proof.STATUS.read_bytes() == before, 'Status changed during verification; retry without overwriting')
        os.replace(temporary, proof.STATUS)
        temporary = None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    print(json.dumps({'status': entry['status'], 'passed': entry['passed_cases'], 'required': 6,
                      'qualification': 'M3_HOLD', 'performance_claim': False}))


if __name__ == '__main__':
    main()
