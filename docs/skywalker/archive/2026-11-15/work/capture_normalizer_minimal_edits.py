"""Replay and preserve finished minimal source-edit capability evidence without executing outputs."""
import argparse
import math
from pathlib import Path
import sys
import types

import capture_normalizer_f862_v3 as common
import prepare_normalizer_minimal_edits as prep


def load_runtime(frozen):
    """Load authenticated source directly, without ambient imports or historical bytecode."""
    names = ('m3_normalizer_reuse', 'm3_normalizer_edits', 'm3_normalizer_minimal_edits')
    previous = {name: sys.modules.get(name) for name in names}
    try:
        for name in names:
            path = frozen / (name + '.py')
            module = types.ModuleType(name)
            module.__file__ = str(path)
            sys.modules[name] = module
            exec(compile(path.read_bytes(), str(path), 'exec'), module.__dict__)
        return module
    finally:
        for name, old in previous.items():
            if old is None:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = old


def verify_registration(frozen, edits):
    manifest = edits.read(frozen / 'registration.json')
    prepared = edits.read(frozen / 'preparation.json')
    template = edits.read(frozen / 'm3-normalizer-minimal-edits-v1-template.json')
    for field in ('schema', 'status', 'cases', 'targets', 'phases', 'modes', 'timeouts',
                  'qualification', 'performance_claim', 'unqualified', 'protocol'):
        common.require(manifest[field] == template[field], 'Registration scope differs: ' + field)
    common.require(prepared['status'] == 'REGISTERED_NOT_EXECUTED'
                   and prepared['registration_sha256'] == common.sha(frozen / 'registration.json')
                   and manifest['runtime_files'] == prepared['runtime_files'] == edits.runtime_hashes()
                   and manifest['patches'] == edits.PATCHES, 'Runtime/registration binding differs')
    reviewed = frozen / 'provenance/reviewed-runtime.json'
    review = edits.read(reviewed)
    common.require(common.sha(reviewed) == prepared['runtime_review_sha256']
                   and review['status'] == 'REVIEWED_FOR_FREEZE'
                   and set(review['files']) == set(prep.NEW_FILES)
                   and all(review['files'][name] == manifest['runtime_files'][name] for name in prep.NEW_FILES),
                   'Reviewed runtime binding differs')
    common.require(prepared['historical_edits_bundle'] == {'path': str(prep.HISTORICAL), 'sha256': prep.HISTORICAL_SHA},
                   'Historical edit dependency provenance differs')
    edits.reuse.verify_bundle(prep.HISTORICAL, prep.HISTORICAL_SHA)
    old = edits.read(prep.HISTORICAL / 'bundle-sha256.json')['files']
    common.require(all(manifest['runtime_files'][name] == old[name] for name in prep.OLD_FILES),
                   'Historical helper bytes differ')
    seed, original, base, proof, _ = edits.seed_context(manifest['seed_bundle'])
    common.require(manifest['base_command'] == base and manifest['baseline_behavior'] == edits.baseline_behavior(seed, base)
                   and manifest['seed_artifact'] == proof['artifact']
                   and manifest['upstream'] == {'binary': original['binary'], 'binary_sha256': original['binary_sha256']},
                   'Seed source/command/behavior binding differs')
    edits.output_paths(manifest)
    record = frozen / 'candidate-binary.json'
    binary = edits.read(record)
    common.require(manifest['candidate']['provenance'] == {'path': str(record), 'sha256': common.sha(record)}
                   and common.sha(record) == prepared['binary_record_sha256']
                   and prepared['explicit_binary_record']['sha256'] == common.sha(record)
                   and binary['snapshot'] == prepared['binary_snapshot']
                   and binary['revision'] == prepared['binary_revision']
                   and all(manifest['candidate'][field] == binary[field]
                           for field in ('revision', 'binary', 'binary_sha256')), 'Candidate provenance differs')
    proofs = {}
    common.require(set(prepared['proof_inputs']) == {'build_log', 'commit_proof', 'source_verification'},
                   'Binary proof closure differs')
    for field, binding in prepared['proof_inputs'].items():
        relative = Path(binding['frozen_path'])
        source = frozen / relative
        common.require(not relative.is_absolute() and '..' not in relative.parts
                       and source.resolve().is_relative_to(frozen) and not source.is_symlink()
                       and common.sha(source) == binding['sha256'] == binary[field + '_sha256']
                       and binding['original_path'] == binary[field], 'Frozen binary proof differs: ' + field)
        proofs[field] = source
    commit, verification = edits.read(proofs['commit_proof']), edits.read(proofs['source_verification'])
    common.require(commit['revision'] == verification['revision'] == binary['revision']
                   and commit['tree'] == binary['tree'] and commit['snapshot'] == binary['snapshot']
                   and not verification['substantive_source_mismatches']
                   and 'Build completed successfully' in proofs['build_log'].read_text()
                   and common.sha(frozen / 'provenance/candidate-snapshot.json')
                       == binary['snapshot_manifest_sha256'] == commit['snapshot_manifest_sha256'],
                   'Build/commit/mirror/source manifest differs')
    for selected in (manifest['upstream'], manifest['candidate']):
        path = Path(selected['binary'])
        common.require(path.is_absolute() and path.resolve() == path and not path.is_symlink()
                       and common.sha(path) == selected['binary_sha256'], 'Registered binary changed')
    common.require(Path(binary['binary']).stat().st_size == binary['binary_bytes'], 'Candidate binary length differs')
    return manifest, base, seed, proof


def readonly_inventory(base, edits):
    common.require(common.sha(base['inventory']) == base['inventory_sha256'], 'Registered source inventory changed')
    expected = {}
    for name, row in edits.read(base['inventory']).items():
        relative = Path(name)
        common.require(not relative.is_absolute() and '..' not in relative.parts, 'Source inventory path escapes')
        value = {'kind': row['kind'], 'mode': row['mode_before_readonly']}
        if row['kind'] == 'symlink':
            value['target'] = row['target']
        else:
            value['mode'] &= ~0o222
            if row['kind'] == 'file':
                value.update(size=row['bytes'], sha256=row['sha256'])
        expected[name] = value
    return expected


def assess(root, case, manifest, base, frozen, edits):
    """Additional capture binding beyond the runner's standalone raw-evidence replay."""
    result = edits.read(root / 'result.json')
    recorded = edits.read(root / 'manifest.json')
    kind, arm = edits.case_parts(case)
    common.require(recorded['manifest'] == manifest and recorded['case'] == result['case'] == case
                   and recorded['registration'] == {'path': str(frozen / 'registration.json'),
                                                    'sha256': common.sha(frozen / 'registration.json')}
                   and result['qualification'] == 'M3_HOLD' and result['performance_claim'] is False,
                   'Run/registration identity differs')
    selected = manifest['upstream'] if arm == 'upstream' else manifest['candidate']
    commands = {phase: edits.phase_command(base, root, arm, phase, selected['binary']) for phase in edits.PHASES}
    common.require(recorded['commands'] == commands, 'Registered commands/source view differ')
    common.require(result['status'] in (edits.PASS, 'FAILED_OR_INCOMPLETE'), 'Unknown result status')
    if result['status'] == edits.PASS:
        common.require(result.get('checks_passed') is True and result.get('cleanup_passed') is True
                       and not result.get('cleanup_error') and not result.get('error'), 'Inconsistent passing result')
        replayed = edits.verify_case(root)
        expected = readonly_inventory(base, edits)
        before = edits.read(root / 'inventories/baseline.json')
        after = edits.read(root / 'inventories/edited.json')
        common.require(before == expected, 'Staged baseline is not the registered readonly source')
        common.require(edits.inventory_delta(before, after, kind) == replayed['source_delta']
                       and edits.read(root / 'inventories/final.json') == after, 'Staged source delta differs')
        common.require(edits.helpers().benchmark.snapshot(root / 'source') == after,
                       'Owned final source bytes changed before capture')
        source_identity = edits.read(root / 'inventories/source-view.json')
        common.require(source_identity == edits.helpers().workload_cache.identity(root / 'source'),
                       'Owned source directory was replaced')
        live_caches = edits.reuse.cache_identity(root)
        for phase in edits.PHASES:
            directory = root / phase
            common.require(edits.read(directory / 'cache-identities.json') == live_caches,
                           'Owned cache/output directories were replaced before capture')
            native = edits.read(directory / 'native-result.json')
            common.require(native['instance']['binary_sha256'] == selected['binary_sha256']
                           and native['cwd'] == str(root / 'source')
                           and native['argv'] == commands[phase]['argv'], 'Native command/source/binary differs')
            common.require((directory / 'profile.json.gz').is_file()
                           and (directory / 'profile.json.gz').stat().st_size > 0, 'Missing native profile')
        shutdown = edits.read(root / 'final-shutdown/native-result.json')
        common.require(not shutdown.get('accounting_errors')
                       and shutdown['instance']['binary_sha256'] == selected['binary_sha256'],
                       'Shutdown process accounting/binary differs')
        lifecycle = result['lifecycle']
        common.require(all(type(lifecycle.get(name)) in (int, float)
                           and math.isfinite(lifecycle[name]) and lifecycle[name] >= 0
                           for name in ('wall_seconds', 'harness_process_cpu_seconds')), 'Invalid lifecycle accounting')
        common.require(all(type(span['start_ns']) is int and type(span['end_ns']) is int
                           and 0 <= span['start_ns'] <= span['end_ns']
                           and span['end_ns'] / 1e9 <= lifecycle['wall_seconds']
                           for span in result['costs']), 'Named span escapes lifecycle')
        expected_costs = ['admission', 'owned_source_copy', 'baseline_seed_copy']
        expected_costs.extend(phase + suffix for phase in edits.PHASES for suffix in ('_native', '_oracles'))
        expected_costs.append('shutdown_and_retirement_tail')
        spans = result['costs']
        common.require([span['operation'] for span in spans] == expected_costs
                       and all(type(span.get('seconds')) in (int, float) and math.isfinite(span['seconds'])
                               and abs(span['seconds'] - (span['end_ns'] - span['start_ns']) / 1e9) < 1e-9
                               for span in spans)
                       and all(left['end_ns'] <= right['start_ns'] for left, right in zip(spans, spans[1:])),
                       'Missing or inconsistent charged preparation/retrieval/retirement spans')
        if arm != 'upstream':
            oracle = recorded['upstream_oracle']
            authenticated = edits.verify_upstream_oracle(manifest, oracle)
            common.require(replayed['differential'] == authenticated['cases'][kind]['differential'],
                           'Captured candidate differs from sealed upstream')
    return result


def capture(evidence, bundle_sha, case):
    scripts = [Path(__file__).resolve(), Path(prep.__file__).resolve(), Path(common.__file__).resolve()]
    script_pins = {path: common.sha(path) for path in scripts}
    evidence = evidence.resolve(strict=True)
    common.require(evidence.is_relative_to(prep.WORK / 'results/skywalker-m3-normalizer-minimal-edits'),
                   'Evidence outside edit results')
    frozen = evidence / 'frozen'
    common.verify_bundle(frozen, bundle_sha)
    edits = load_runtime(frozen)
    manifest, base, seed, proof = verify_registration(frozen, edits)
    common.require(case in manifest['cases'] == list(edits.CASES), 'Unknown edit case')
    root = Path(manifest['namespace']) / case
    common.require(root.resolve(strict=True) == root and root.is_relative_to('/home/jgett'), 'Unsafe case root')
    common.require_stopped(root)
    result = assess(root, case, manifest, base, frozen, edits)
    files = common.run_files(root, (*edits.PHASES, 'final-shutdown', 'inventories'))
    for path in sorted(frozen.rglob('*')):
        common.require(not path.is_symlink(), 'Frozen registration has a symlink')
        if path.is_file():
            files.append((path, Path('registration') / path.relative_to(frozen)))
    files.append((Path(base['inventory']), Path('provenance/original-source-inventory.json')))
    patch_path = root / 'source' / edits.PATCHES[result['kind']]['path']
    if patch_path.is_file():
        common.require(not patch_path.is_symlink() and patch_path.resolve().is_relative_to(root / 'source'),
                       'Edited source path escapes')
        files.append((patch_path, Path('provenance/edited-source') / patch_path.name))
    recorded = edits.read(root / 'manifest.json')
    if recorded.get('upstream_oracle') is not None:
        binding = recorded['upstream_oracle']
        common.require(common.sha(binding['path']) == binding['sha256'], 'Upstream oracle changed before capture')
        files.append((Path(binding['path']), Path('provenance/upstream-oracle.json')))
    artifacts = {phase: {label: {'sha256': value['sha256'], 'bytes': value['bytes'],
                                'file': None if phase == edits.PHASES[0] else 'run/' + phase + '/executables/' + edits.BASENAMES[label]}
                         for label, value in row.get('outputs', {}).items()}
                 for phase, row in result.get('phases', {}).items()}
    assessment = {'case': case, 'status': result['status'], 'source_delta': result.get('source_delta'),
        'differential': result.get('differential'), 'artifacts': artifacts, 'lifecycle': result.get('lifecycle'),
        'materialization': {phase: row.get('materialization') for phase, row in result.get('phases', {}).items()},
        'error': result.get('error'), 'cleanup_error': result.get('cleanup_error'),
        'scope': 'One captured four-invocation minimal edit case; passing candidates require a new upstream differential. '
                 'Cached absence, local production, explicit retrieval and preexisting bytes are distinct for two '
                 'selected executable paths. No transient/whole-closure unnecessary-byte, remote executor, '
                 'concurrent producer, semantic graph, whole-heap, performance or M3 qualification.'}
    common.require(all(common.sha(path) == digest for path, digest in script_pins.items()),
                   'Capture helper changed before preservation')
    common.preserve(evidence / (case + '-capture'), files, assessment, scripts, frozen, bundle_sha, root)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', type=Path)
    parser.add_argument('--bundle-sha256', required=True)
    parser.add_argument('--case', required=True)
    args = parser.parse_args()
    capture(args.evidence, args.bundle_sha256, args.case)
