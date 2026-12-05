"""Verify frozen native catalog scale counters; never classify them as whole-graph memory."""
from pathlib import Path
import hashlib
import json
import sys

work = Path(__file__).resolve().parent
snapshot, evidence = sys.argv[1:]
for name in (snapshot, evidence):
    assert name.replace('-', '').isalnum()
folder = work / 'results/skywalker-paging' / evidence
summary = json.loads((folder / 'summary.json').read_text())
target = 'lib/buildtool/SkyWalkerRequestCatalogIntegrationTest'
row = next(row for row in summary['targets'] if row['target'] == target)
assert row['status'] == 'PASS' and row['failed_testcases'] == 0
log = folder / target / 'test.log'
log_hash = hashlib.sha256(log.read_bytes()).hexdigest()
assert log_hash == row['files']['test.log']
records = [json.loads(line.removeprefix('SKYWALKER_CATALOG_SCALE '))
           for line in log.read_text().splitlines()
           if line.startswith('SKYWALKER_CATALOG_SCALE ')]
records.sort(key=lambda row: row['entries'])
assert [row['entries'] for row in records] == [64, 1024, 4096, 16384]
for row in records:
    assert row['target_window'] == 2 and row['parsing_events'] == 1
    assert 0 < row['peak_page_rows'] <= 32
    assert 0 < row['peak_page_bytes'] <= 65536
    assert row['native_listing_peak'] == row['entries']
manifest = work / 'build-snapshots' / snapshot / 'candidate-snapshot.json'
result = {
    'snapshot': snapshot,
    'manifest_sha256': hashlib.sha256(manifest.read_bytes()).hexdigest(),
    'test_log': str(log.relative_to(work)),
    'test_log_sha256': log_hash,
    'status': 'PASS_SCOPED_CATALOG_PAGE_BOUNDS',
    'records': records,
    'scope': 'Exact catalog counters from native functional scale cases; not sampled heap or a timing study.',
    'whole_graph_memory_qualified': False,
    'limitations': ['Native directory listing grows with input.',
                    'Final native event/result collections remain eager.',
                    'No 8/32/128MiB all-owned-memory or confidence-interval gate is claimed.'],
}
output = work / 'results/skywalker-paging' / (snapshot + '-catalog-scale.json')
with output.open('x') as stream:
    json.dump(result, stream, indent=2)
    stream.write('\n')
print(json.dumps(result))
