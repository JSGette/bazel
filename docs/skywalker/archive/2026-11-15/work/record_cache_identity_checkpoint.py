"""Record full native regression and keep scoped measurement and binary provenance separate."""
import argparse
from copy import deepcopy
import hashlib
import json
import os
import subprocess
import tempfile
import update_invocation_status as proof

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('snapshot')
args = parser.parse_args()
commit, provenance = proof.validate_snapshot(args.snapshot)
runs, identities, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, cases, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    identities.update(cases)
    skips.update(skipped)
    targets.update(names)
assert len(targets) == 108
assert {'lib/skywalker/NativeRunfilesIdentityAdapterTest',
        'lib/skywalker/NativeRunfilesMetadataIdentityTest',
        'lib/skywalker/NativeRunfilesMappingIdentityTest',
        'lib/skywalker/NativeRunfilesValueCodecTest',
        'lib/actions/ActionsTests', 'lib/analysis/RunfilesTest',
        'skyframe/SkyframeTests'} <= targets
assert 'skyframe/InvocationDependencyCampaignTest' not in targets
assert 'lib/skywalker/NativeRunfilesIdentityObserverTest' not in targets
log = proof.EVIDENCE / (args.snapshot + '-all-native.log')
assert 'Build completed successfully' in log.read_text() and '108 tests pass' in log.read_text()
python_log = proof.EVIDENCE / (args.snapshot + '-python-harness.log')
assert 'Ran 131 tests' in python_log.read_text() and python_log.read_text().rstrip().endswith('OK')
study = proof.WORK / 'results/skywalker-m0/v5-193-study-1'
registered = proof.read_json(study / 'registration.json')
for name, pin in registered['config']['source_pins'].items():
    data = subprocess.check_output(['git', '-C', str(proof.WORK / 'skywalker'),
                                   'show', commit['revision'] + ':scripts/skywalker/' + name])
    assert hashlib.sha256(data).hexdigest() == pin['sha256'], name
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'deliverable_artifacts', 'latest_tested_checkpoint', 'source_tree',
    'milestones', 'latest_validation_binary')}
entry = {
    'status': 'FULL_NATIVE_REGRESSION_PASS', 'snapshot': args.snapshot,
    'source_revision': commit['revision'], 'source_committed': True,
    'provenance': provenance, 'native_runs': runs,
    'native_unique_cases': len(identities), 'native_passed_cases': len(identities - skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'python_harness_log': proof.link(python_log),
    'python_harness_log_sha256': proof.digest(python_log), 'python_harness_cases': 131,
    'implemented': [
        'The finite standalone runfiles adapter supports native mapping-cache-enabled trees within unchanged size limits. Pages strongly retain only charged cache cells; their maps and native contents remain weak.',
        'Live maps are validated against authenticated native semantics and exact canonical artifact identities before reuse and commit, including mappings created or replaced after publication.',
        'Canonical lower identities are admitted before native cache publication. A cancelled restore cannot strand an escaped map with unregistered artifact identities; concurrent winners use bounded retries.',
        'Nineteen mapping identity tests include original artifact collection, retained-map cancellation, concurrent cold restore, retirement, active-close fencing, mutation rejection and exact declared-charge refunds.',
        'Versioned v5 registration and raw replay tools are now committed. All ten runtime helper sources match the separate 52-invocation measurement on validation binary193.',
    ],
    'limits': [
        'Production runfiles paging is still disconnected. Supporting original small native shapes does not establish the full real-workload graph closure.',
        'Per-page limits remain 16 files, 64 identity nodes and 256 edges; wide-workload large/deep runfiles trees remain outside this finite subset.',
        'The scope excludes arbitrary concurrent mutation during an operation. Native semantic fields must be stable for their generation.',
        'Declared working-space/cell/weak-slot reservations do not measure or bound the complete native heap or caller-retained values.',
        'The v5 observer study applies to immutable binary193 and its registered four-action fixture, not automatically to this new source or broader workloads.',
        'Production graph activation, all growing native allocations, native order campaign, memory plateau and remaining M3 cohorts still require independent proofs.',
    ],
    'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False,
}
status['post_checkpoint_prototypes']['bounded_cached_runfiles_identity'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = (
    'INCOMPLETE: bounded native runfiles identity and cache lifetimes pass full regression; '
    'production graph/paging closure and M0-M3 qualification remain open')
status['source_state'] = (
    f"Source {commit['revision']} is immutable {args.snapshot}: {len(identities-skips)} native "
    f"cases passed and {len(skips)} skipped across {len(targets)} targets; 131 Python harness cases passed. "
    'Runfiles identity remains standalone. The latest validation and packaged binaries keep their '
    'separate provenance; M0-M3 remain incomplete.')
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(identities),
    latest_incremental_source_executed_cases=len(identities-skips),
    latest_incremental_source_skipped_cases=len(skips), latest_full_native_targets=len(targets))
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'revision': commit['revision'], 'native_passed': len(identities-skips),
                  'native_skipped': len(skips), 'native_targets': len(targets),
                  'python_harness_cases': 131, 'qualification': 'M0_M3_INCOMPLETE'}))
