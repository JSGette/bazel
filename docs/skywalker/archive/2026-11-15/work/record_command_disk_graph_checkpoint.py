"""Record actual opt-in command selection with explicit opaque-ownership limitations."""
from copy import deepcopy
import json
import os
import sys
import tempfile
import update_invocation_status as proof

snapshot, = sys.argv[1:]
commit, provenance = proof.validate_snapshot(snapshot)
runs, cases, skips, targets = [], set(), set(), set()
for label in commit['validation']:
    run, identities, skipped, names = proof.validate_run(label, commit)
    runs.append(run)
    cases.update(identities)
    skips.update(skipped)
    targets.update(names)
assert len(targets) == 114
assert {'lib/buildtool/SkyWalkerCommandDiskGraphIntegrationTest',
        'lib/skywalker/CommandDiskGraphSessionTest', 'lib/skywalker/BoundedOpaqueGraphCodecTest',
        'skyframe/DiskBackedProcessableGraphTest', 'skyframe/OwnedGraphEvaluatorTest',
        'skyframe/SkyframeTests', 'lib/skywalker/NativeRunfilesIdentityAdapterTest',
        'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest'} <= targets
log = proof.EVIDENCE / (snapshot + '-all-native.log')
assert 'Build completed successfully' in log.read_text() and '114 tests pass' in log.read_text()
attempts = []
for name, marker, cause in (
        ('paging206-focused-native.log', 'Unable to run tests',
         'Root invocation used the wrong package for the evaluator-retirement target; zero tests ran.'),
        ('paging206-focused-targets-v2-native.log', 'FAILED TO BUILD',
         'Session fixture instantiated a differencer interface and accessed a package-private fault hook.'),
        ('paging207-focused-native.log', '2 tests FAILED',
         'Command fixture confused eager reconstruction with DONE payload reads; populated cancellation '
         'fixture incorrectly expected prior-page ownership to disappear before its active attempt retired.')):
    path = proof.EVIDENCE / name
    assert marker in path.read_text()
    attempts.append({'log': proof.link(path), 'sha256': proof.digest(path), 'cause': cause})
failed = proof.EVIDENCE / 'paging207-focused/summary.json'
assert sum(row['failed_testcases'] for row in proof.read_json(failed)['targets']) == 5
attempts[-1].update(summary=proof.link(failed), summary_sha256=proof.digest(failed))
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = {name: deepcopy(status[name]) for name in (
    'revision', 'source_tree', 'deliverable_artifacts', 'latest_tested_checkpoint',
    'latest_validation_binary', 'milestones')}
entry = {'status': 'FINITE_COMMAND_DISK_GRAPH_NATIVE_PASS', 'snapshot': snapshot,
    'source_revision': commit['revision'], 'source_committed': True, 'provenance': provenance,
    'native_runs': runs, 'native_unique_cases': len(cases), 'native_passed_cases': len(cases - skips),
    'native_skipped_cases': len(skips), 'native_targets': len(targets),
    'native_log': proof.link(log), 'native_log_sha256': proof.digest(log),
    'prior_failed_attempts': attempts,
    'implemented': [
        'Default-off command selection installs a fresh disk graph before sync, reset and precomputed injection for the supported incremental SkyWalker build mode.',
        'The evaluator owns an exact release callback; command ownership keeps raw native aliases alive through final observers, then terminal discard clears the registry and deletes the command database.',
        'A constructor cleanup failure carries the exact still-owned JDBC connection to its caller; retry closes that owner before any reservation release.',
        'Native command fixtures prove real filegroup/genrule execution and SQL payload reads with exact native value identity through both final observer boundaries, including early evaluator reset.',
        'Publication matching scans at most the weak-slot set plus captured nodes once using a temporary identity index; mapping validation compares native natural TreeMap entries in order.',
        'Matching workspace disappears before reservation callbacks; cancellation keeps existing pages, native partitions and charges until active attempts retire.',
    ],
    'limits': [
        'The graph codec stores opaque handles backed by strong native pins for this command only; it does not serialize the transitive native closure or provide cross-command graph reuse.',
        'Registry slot and pin accounting uses declared units. It does not measure or bound transitive native heap, JDBC heap, whole-process memory or memory plateau.',
        'The command graph rejects optional action/runfiles/package/native-filegroup pagers and incompatible execution modes. It has no unreported fallback to an in-memory graph.',
        'Finite runfiles admission limits are unchanged; wider provider/runfiles closure, source/shared edits, newcomers, recursive parity and M0-M3 measurement/heap gates remain open.',
        'The 10000-seed evaluator campaign and the real cgo/reuse workload evidence remain bound to parent paging204 and its separately pinned binary; this source checkpoint does not replace that binary.',
    ], 'qualification': 'M0_M3_INCOMPLETE', 'performance_claim': False}
status['post_checkpoint_prototypes']['command_owned_disk_graph_activation'] = entry
status['latest_source_revision'] = commit['revision']
status['overall_status'] = ('INCOMPLETE: finite command disk-graph activation passes native regression; '
    'parent binary passes cgo/runfiles and all twelve reuse cases. Transitive native memory, wider '
    'closure, edit/newcomer cohorts and M0-M3 qualification remain open.')
status['source_state'] = (f"Source {commit['revision']} is immutable {snapshot}: "
    f"{len(cases - skips)} native cases passed and {len(skips)} skipped across {len(targets)} targets. "
    'Command disk-graph selection and terminal ownership pass native integration. Opaque same-command '
    'pins preserve native identities; transitive heap reclamation and persistent graph reuse are unproved. '
    'The separately recorded paging204 binary owns the real cgo and twelve-case reuse results.')
status['implementation'] = [
    'A default-off command-owned disk graph drives the supported native incremental SkyWalker build, '
    'preserving raw native aliases through final observers and retiring its opaque registry at command end.'
    if line == 'A separate experimental disk graph drives native memoizing evaluation/invalidation '
               'with lazy metadata views and explicit wrapper reservations; production factories do not select it.'
    else line for line in status['implementation']]
status['latest_evidence']['latest_source_commit'] = provenance['commit']
status['latest_evidence']['latest_source_incremental_runs'] = [run['summary'] for run in runs]
status['validation_totals'].update(latest_incremental_source_unique_cases=len(cases),
    latest_incremental_source_executed_cases=len(cases - skips), latest_incremental_source_skipped_cases=len(skips),
    latest_full_native_targets=len(targets))
assert all(status[name] == value for name, value in protected.items())
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = proof.Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'snapshot': snapshot, 'revision': commit['revision'], 'passed': len(cases - skips),
    'skipped': len(skips), 'targets': len(targets), 'qualification': 'M0_M3_INCOMPLETE'}))
