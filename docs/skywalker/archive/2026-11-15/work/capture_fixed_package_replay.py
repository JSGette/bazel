"""Preserve actual dual-zero replay evidence, excluding disposable instance directories."""
from pathlib import Path
import hashlib
import json
import shutil
import sys

work = Path(__file__).resolve().parent
label = sys.argv[1]
assert label.isalnum()
frozen = work / 'results/skywalker-paging' / (label + '-diagnostics') / 'frozen-harness'
registration = json.loads((frozen / 'native-controls-prepared.json').read_text())
source = Path(registration['output_root'])
report = json.loads((source / 'diagnostic-summary.json').read_text())
assert report['status'] == 'PASS' and len(report['cohorts']) == 4
revision = registration['binary_provenance']['revision']
output = work / 'results/skywalker-paging' / (revision[:8] + '-dual-zero-evidence-r2')
output.mkdir(exist_ok=False)
hashes = {}


def copy(path, relative):
    if not path.is_file():
        return
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    dest = output / relative
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(path, dest)
    assert hashlib.sha256(dest.read_bytes()).hexdigest() == digest
    assert hashlib.sha256(path.read_bytes()).hexdigest() == digest
    hashes[relative] = {'sha256': digest, 'bytes': dest.stat().st_size}


copy(source / 'diagnostic-summary.json', 'raw/diagnostic-summary.json')
summary = []
for cohort in report['cohorts']:
    root = source / cohort['cohort']
    for name in ('results.json', 'manifest.json', 'schedule.json', 'ownership.json',
                 'source-before.json', 'source-after.json', 'host-before.json',
                 'host-after.json', 'harness-benchmark.py'):
        copy(root / name, 'raw/' + cohort['cohort'] + '/' + name)
    rows = []
    for stage in root.glob('b*-*/*'):
        if not stage.is_dir() or stage.name not in ('preparation', 'measured', 'shutdown'):
            continue
        for name in ('result.json', 'console.log', 'bep.jsonl', 'execution.json',
                     'profile.json.gz', 'process-samples.json', 'paging-inventory-assessment.json'):
            copy(stage / name, 'raw/' + (stage / name).relative_to(source).as_posix())
        assessment = stage / 'paging-inventory-assessment.json'
        if assessment.exists():
            data = json.loads(assessment.read_text())
            obs = data
            rows.append({'stage': stage.name, 'status': data['status'],
                'action': obs['action']['snapshot'], 'package': obs['package']['snapshot'],
                'action_unsupported_attempts': obs['action']['unsupported_registration_attempts'],
                'package_unsupported_attempts': obs['package']['unsupported_registration_attempts'],
                'retained_graph_nodes': obs['inventory']['classified_nodes'],
                'nodes_by_function': obs['inventory']['nodes_by_function']})
    summary.append({'cohort': cohort['cohort'], 'status': cohort['status'], 'stages': rows})
for path in frozen.rglob('*'):
    if path.is_file() and '__pycache__' not in path.parts:
        copy(path, 'registration/' + path.relative_to(frozen).as_posix())
facts = {'status': 'FUNCTIONAL_AND_DIAGNOSTIC_PASS', 'revision': revision,
         'binary_sha256': registration['binary_provenance']['binary_sha256'],
         'cohorts': summary, 'performance_claim': False, 'qualification': 'M0_M3_INCOMPLETE',
         'limits': registration['limits'] if 'limits' in registration else [
             'Soft encoded-payload targets, not heap bounds.',
             'Retained graph counts are not requested semantic identity coverage.',
             'Restart reuses native caches; pager handles are session scoped.'],
         'prior_failure': '../244bc474-dual-zero-failure-v2/failure-summary.json'}
with (output / 'summary.json').open('x') as stream:
    json.dump(facts, stream, indent=2)
    stream.write('\n')
hashes['summary.json'] = {'sha256': hashlib.sha256((output / 'summary.json').read_bytes()).hexdigest(),
                          'bytes': (output / 'summary.json').stat().st_size}
with (output / 'evidence-sha256.json').open('x') as stream:
    json.dump({'files': hashes}, stream, indent=2)
    stream.write('\n')
print(json.dumps({'output': str(output), 'files': len(hashes), 'cohorts': len(summary),
                  'stages': sum(len(row['stages']) for row in summary)}))
