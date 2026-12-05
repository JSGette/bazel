"""Copy existing final test evidence only; never runs builds or changes source."""
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil
import xml.etree.ElementTree as ET

workspace = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
runtime = Path('/mnt/skywalker-20261113')
source = workspace / 'work/skywalker'
out = workspace / 'work/results/skywalker-native'
testroot = runtime / 'candidate-output/execroot/_main/bazel-out/k8-fastbuild/testlogs/src/test/java/com/google/devtools/build/lib'
source_status = json.loads((workspace / 'work/native-evidence-source-status.json').read_text(encoding='utf-8-sig'))
commit = source_status['commit']
assert commit == '16bbe8ef0468f4004713079409f65f8f4dde28cf'
assert source_status['clean']
out.mkdir(parents=True, exist_ok=True)

def copy(path, relative):
    target = out / relative
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(path, target)
    return str(relative)

for name in ['final-formatted-tests-13.log', 'ui-tests-14.log', 'candidate-build-13.log']:
    copy(runtime / 'logs' / name, Path('invocations') / name)

# Earlier failures remain separate and are never counted as passing final results.
for path in sorted((runtime / 'logs').glob('*.log')):
    if path.name.startswith('candidate-test-') or path.name in ['core-semantics-08.log', 'core-semantics-10.log']:
        copy(path, Path('earlier-runs') / path.name)
earlier_native = runtime / 'evidence/native-codec-probe-snapshot06-failed.log'
if earlier_native.exists():
    copy(earlier_native, Path('earlier-runs') / earlier_native.name)

targets = [
    'buildtool/SkyWalkerBuildIntegrationTest',
    'buildtool/SkyWalkerDiscoveryOrderIntegrationTest',
    'buildtool/SkyWalkerGraphRetentionIntegrationTest',
    'skywalker/NativeSerializationProbeTest',
    'skywalker/ByteBudgetTest',
    'skywalker/SqliteCompletionStoreTest',
    'buildtool/SkymeldBuildIntegrationTest',
    'buildtool/BuildResultListenerIntegrationTest',
    'outputfilter/OutputFilterTests',
    'runtime/RuntimeTests',
]
summaries = []
case_rows = ['target\txml\tclass\ttestcase\tstatus\tseconds']
retention = []
for target in targets:
    directory = testroot / target
    reports = []
    counts = Counter()
    classes = Counter()
    assert directory.is_dir(), directory
    xmls = sorted(directory.rglob('test.xml'))
    assert xmls, target
    for xml in xmls:
        relative = Path('testlogs') / target / xml.relative_to(directory)
        copy(xml, relative)
        tree = ET.parse(xml)
        cases = tree.findall('.//testcase')
        local = Counter()
        for case in cases:
            status = ('failure' if case.find('failure') is not None else
                      'error' if case.find('error') is not None else
                      'skipped' if case.find('skipped') is not None else 'passed')
            local[status] += 1
            classes[case.attrib.get('classname', '')] += 1
            case_rows.append('\t'.join([target, str(relative), case.attrib.get('classname', ''),
                                        case.attrib.get('name', ''), status, case.attrib.get('time', '')]))
        counts.update(local)
        reports.append({'path': str(relative), 'actual_testcase_elements': len(cases),
                        'outcomes': dict(local),
                        'timestamps': sorted({s.attrib['timestamp'] for s in tree.findall('.//testsuite') if s.attrib.get('timestamp')})})
    for log in sorted(directory.rglob('test.log')):
        copy(log, Path('testlogs') / target / log.relative_to(directory))
        for line in log.read_text(errors='replace').splitlines():
            if line.startswith('SKYWALKER_RETENTION '):
                retention.append(json.loads(line.removeprefix('SKYWALKER_RETENTION ')))
    summaries.append({'target': '//src/test/java/com/google/devtools/build/lib/' + target.replace('/', ':', 1),
                      'actual_testcases': sum(counts.values()), 'outcomes': dict(counts),
                      'classes': dict(classes), 'reports': reports,
                      'cached': target == 'skywalker/ByteBudgetTest',
                      'filter_scope': 'UiStateTrackerTest and SkymeldUiStateTrackerTest only; not all RuntimeTests' if target == 'runtime/RuntimeTests' else None})
(out / 'testcase-outcomes.tsv').write_text('\n'.join(case_rows) + '\n')
(out / 'retention-records.json').write_text(json.dumps(retention, indent=2) + '\n')
assert len(retention) == 3

native = testroot / 'skywalker/NativeSerializationProbeTest/test.outputs'
observations = native / 'native-serialization-observations.tsv'
copy(observations, Path('native-serialization-observations-snapshot13.tsv'))
status_by_key = {}
for line in observations.read_text().splitlines():
    fields = line.split('\t')
    if len(fields) > 5 and fields[1] == 'VALUE':
        status_by_key[fields[2]] = fields[5]
captures = native / 'native-record-captures'
assert captures.is_dir()
capture_rows = []
binary_hash_sizes = {}
for attempt in sorted(captures.iterdir()):
    assert attempt.is_dir()
    key = (attempt / 'attempt.txt').read_text().strip()
    assert key in status_by_key, key
    files = sorted(attempt.iterdir())
    binaries = [p for p in files if p.suffix == '.bin']
    for path in files:
        assert path.is_file()
        copy(path, Path('native-record-captures') / path.relative_to(captures))
        if path.suffix == '.bin':
            binary_hash_sizes[hashlib.sha256(path.read_bytes()).hexdigest()] = path.stat().st_size
    capture_rows.append({'directory': attempt.name, 'key': key,
                         'observation_status': status_by_key[key],
                         'root_bytes': (attempt / 'root.bin').stat().st_size if (attempt / 'root.bin').exists() else None,
                         'chunk_files': sum(p.name.startswith('chunk-') for p in binaries),
                         'binary_files': len(binaries), 'binary_bytes': sum(p.stat().st_size for p in binaries)})
(out / 'native-record-capture-index.json').write_text(json.dumps(capture_rows, indent=2) + '\n')

summary = {
    'commit': commit,
    'collected_utc': datetime.now(timezone.utc).isoformat(),
    'source_status_at_collection': 'clean committed source; collector does not modify source or build mirror',
    'test_snapshot': '13 final formatted tests, plus 14 filtered UI tests',
    'invocation_ids': {'snapshot13': '7a41ef5f-f0f5-4a82-b6dc-4e34519af6ad', 'ui14': '26437a5a-d469-4edf-a8fa-e1b231d20246'},
    'count_method': 'Actual testcase XML elements only. Aggregate suite tests attributes are not summed because they include parent suites and filtered-out tests.',
    'targets': summaries,
    'actual_testcases_total': sum(t['actual_testcases'] for t in summaries),
    'overall_outcomes': dict(sum((Counter(t['outcomes']) for t in summaries), Counter())),
    'seeded_discovery': {'junit_testcases': 1, 'native_build_iterations': 100, 'seeds': '0..99', 'evidence': 'Passing oneHundredSeededDirectoryOrdersExecuteBeforeDiscoveryEnds testcase plus committed source loop at SkyWalkerDiscoveryOrderIntegrationTest.java:76; per-iteration causal latch asserts first action completion before the last directory discovery'},
    'retention': {'records': retention, 'interpretation': 'Active target high-water stays within target window 8, while retained completed native graph nodes and edges grow with fixture size. This demonstrates the remaining graph-retention gap, not bounded graph memory or live eviction.'},
    'native_captures': {'attempts': len(capture_rows), 'binary_files': sum(r['binary_files'] for r in capture_rows),
                        'binary_bytes': sum(r['binary_bytes'] for r in capture_rows),
                        'distinct_binary_contents': len(binary_hash_sizes),
                        'distinct_binary_content_bytes': sum(binary_hash_sizes.values()),
                        'scope': 'Actual ObjectCodecs bytes from the tiny native probe, including failure and negative-control attempts. Do not treat all records as reusable values. Native codec context, referenced dependencies and identity validation are still required. No live graph is evicted; no Go workload or representative physical-store performance comparison is claimed.'},
    'earlier_failures': 'Earlier candidate and semantics logs, including the snapshot06 native identity-oracle failure, are preserved in earlier-runs and excluded from final passing counts.',
    'timing_scope': 'JUnit and Bazel elapsed times are validation runtimes, not comparative latency/throughput benchmarks.',
}
assert summary['overall_outcomes'].get('failure', 0) == 0
assert summary['overall_outcomes'].get('error', 0) == 0
(out / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {str(p.relative_to(out)): {'sha256': hashlib.sha256(p.read_bytes()).hexdigest(), 'bytes': p.stat().st_size}
            for p in sorted(out.rglob('*')) if p.is_file() and p.name != 'evidence-sha256.json'}
(out / 'evidence-sha256.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps({'destination': str(out), 'targets': [{k: v for k, v in t.items() if k in ['target', 'actual_testcases', 'outcomes', 'classes']} for t in summaries],
                  'actual_testcases_total': summary['actual_testcases_total'], 'capture_totals': summary['native_captures'],
                  'files': len(manifest) + 1, 'bytes_without_manifest': sum(v['bytes'] for v in manifest.values())}, indent=2))
